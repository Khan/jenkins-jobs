import groovy.json.JsonOutput
import groovy.json.JsonSlurperClassic
import groovy.transform.Field
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

// How long we wait between polls while a run is in progress, in seconds.
// `gh run watch` polls every 3s, which suits a terminal that redraws in
// place; since we print to a log that only scrolls, we poll less often (and
// only print on change).  The cost is up to this many seconds of latency
// noticing a run has finished, which is nothing next to a run's runtime.
@Field POLL_INTERVAL_SECONDS = 20

// How many consecutive failed polls we tolerate before giving up on a run we
// already dispatched.  The GitHub API blips from time to time, and the run
// itself is generally fine when it does.
@Field MAX_POLL_FAILURES = 5

// How many times we try `gh run cancel` when the Jenkins build is
// interrupted while waiting on a run; see _cancelRun.
@Field CANCEL_ATTEMPTS = 3

def _githubApiHeaders(String token) {
    return [[name: "Authorization",
             value: "token ${token}",
             maskValue: true],
            [name: "Accept",
             value: "application/vnd.github+json"]]
}

// The browser URL for a workflow file's run list, e.g.
// https://github.com/Khan/webapp/actions/workflows/webapp-test.yml
// Useful before we know the run ID (and if we never find it).
def workflowUrl(String repo, String workflow) {
    return "https://github.com/${repo}/actions/workflows/${workflow}"
}

// The browser URL for a single workflow run, e.g.
// https://github.com/Khan/webapp/actions/runs/12345678.
// (The GitHub API also returns this as each run's `html_url`; this lets
// callers build the same link from a run ID they already have.)
def runUrl(String repo, String runId) {
    return "https://github.com/${repo}/actions/runs/${runId}"
}

// Dispatch a GitHub Actions workflow and return the run ID (string).
//
// args:
//   repo     - GitHub repo, e.g. "Khan/webapp"
//   workflow - Workflow filename, e.g. "webapp-test.yml"
//   ref      - Branch name to run the workflow on
//   inputs   - Map of string→string workflow inputs (optional)
//   token    - a github token, used to perform the workflow_dispatch
//
// Dispatches the workflow via the GitHub API, tagging the dispatch with a
// unique dispatch_id input, then polls for up to 30s to locate the new run
// and return its ID.
def _dispatch(Map args) {
    // A unique-per-call ID we can use to unambiguously identify our run once
    // it's created. workflow_dispatch doesn't return a run ID synchronously,
    // so we have to poll for it afterward; matching on head_sha/head_branch
    // alone is ambiguous when a concurrent or still-running prior dispatch
    // shares the same ref and SHA (e.g. concurrent merge-branches builds
    // against an unmoved master). The dispatched workflow must template this
    // into its `run-name:` (which GitHub surfaces as `display_title`) for the
    // matching below to work.
    //
    // Built from the job name (without the Jenkins folder path), build
    // number, and a millisecond-precision timestamp so it's also
    // recognizable at a glance in the GitHub Actions run list.
    def dispatchId = ("${env.JOB_NAME.tokenize('/').last()}-${env.BUILD_NUMBER}" +
                       "-${new Date().format('yyyyMMdd-HHmmssSSS')}")
    def inputs = (args.inputs ?: [:]) + [dispatch_id: dispatchId]
    def payload = JsonOutput.toJson([ref: args.ref, inputs: inputs])
    notify.log("GitHub Actions dispatch payload", [
        level: "INFO",
        repo: args.repo,
        workflow: args.workflow,
        // A browsable link to this workflow's run list, so someone reading
        // the log can find the run even before we've resolved its ID.
        workflow_url: workflowUrl(args.repo, args.workflow),
        payload: payload,
    ])

    httpRequest(
        contentType: "APPLICATION_JSON",
        customHeaders: _githubApiHeaders(args.token),
        httpMode: "POST",
        requestBody: payload,
        url: "https://api.github.com/repos/${args.repo}/actions/workflows/${args.workflow}/dispatches")

    // Poll for up to 30s (10 attempts × 3s) to find the new run, scoped to
    // this workflow file and matched by its unique dispatch_id.
    def runId = null
    def htmlUrl = null
    for (def i = 0; i < 10; i++) {
        sleep(3)
        def response = httpRequest(
            customHeaders: _githubApiHeaders(args.token),
            httpMode: "GET",
            url: "https://api.github.com/repos/${args.repo}/actions/workflows/${args.workflow}/runs?event=workflow_dispatch&per_page=10")
        def runs = new JsonSlurperClassic().parseText(response.content)
        for (run in runs.workflow_runs) {
            // display_title is rendered from the workflow's own run-name:
            // template, which is free to prefix it with the workflow name
            // (e.g. "merge-branches <dispatch_id>") -- match on containment
            // rather than exact equality so we don't have to know each
            // workflow's chosen format.
            if (run.display_title?.contains(dispatchId)) {
                runId = run.id.toString()
                // The API hands us the browser URL for the run directly;
                // fall back to constructing it just in case.
                htmlUrl = run.html_url ?: runUrl(args.repo, runId)
                break
            }
        }
        if (runId) break
    }

    if (!runId) {
        error("Timed out waiting for GitHub Actions run ID for " +
              "${args.repo}/${args.workflow} on ref ${args.ref}.  " +
              "Look for a run named ${dispatchId} at " +
              workflowUrl(args.repo, args.workflow))
    }

    // Surface the browsable run URL: the only GitHub URLs we'd otherwise log
    // are api.github.com ones, which aren't useful in a browser.
    notify.log("GitHub Actions run started", [
        level: "INFO",
        repo: args.repo,
        workflow: args.workflow,
        run_id: runId,
        run_url: htmlUrl,
    ])

    // Put the link on the Jenkins build page too, so you don't have to dig
    // through the console output to find the run.  Newline-separated because
    // Jenkins's default (plain-text) markup formatter escapes HTML but does
    // turn newlines into line breaks; we append rather than overwrite in case
    // a single build dispatches more than one workflow.
    def descriptionLine = "GitHub Actions run: ${htmlUrl}"
    currentBuild.description = (currentBuild.description
                                ? "${currentBuild.description}\n${descriptionLine}"
                                : descriptionLine)

    return runId
}

// Thrown when GitHub tells us we're rate limited.  _pollUntilComplete fails
// the build on this right away rather than retrying: the limit can take up
// to an hour to reset, and quietly waiting that out would leave the build
// hanging with no sign of what's wrong.  Failing puts the cause in the build
// output.  (Later builds will fail the same way until the limit resets;
// moving to a GitHub App token, INFRA-11392, is what raises the limit.)
class GithubRateLimitedException extends Exception {
    GithubRateLimitedException(String msg) { super(msg) }
}

// How many jobs we ask for per page of a run's jobs list (GitHub's max).
@Field JOBS_PER_PAGE = 100

// The value of the named response header, or null.  Header names are
// case-insensitive, and GitHub sends them lowercased over some transports.
@NonCPS
String _header(def response, String name) {
    for (def entry in (response.headers ?: [:]).entrySet()) {
        if (entry.key?.equalsIgnoreCase(name) && entry.value) {
            return entry.value[0]
        }
    }
    return null
}

// GET a GitHub API URL, conditionally if we have an ETag for it from an
// earlier response.  Returns a map with `status` (200 or 304), `etag`, and,
// on a 200, `body` (the parsed JSON).  GitHub doesn't count a 304 against
// the rate limit, so polling something that hasn't changed is free.
//
// Throws GithubRateLimitedException if we're rate limited, and a plain
// exception on any other non-success status.
def _conditionalGet(String url, String githubToken, String etag) {
    def headers = _githubApiHeaders(githubToken)
    if (etag) {
        headers += [[name: "If-None-Match", value: etag]]
    }
    def response = httpRequest(
        customHeaders: headers,
        httpMode: "GET",
        url: url,
        // We handle every status ourselves, below.
        validResponseCodes: "100:599",
        // We call this every POLL_INTERVAL_SECONDS; don't log each request.
        quiet: true)
    int status = response.status

    if (status == 304) {
        return [status: 304, etag: etag]
    }
    if (status == 200) {
        return [status: 200,
                etag: _header(response, "ETag"),
                body: new JsonSlurperClassic().parseText(response.content)]
    }

    String content = response.content ?: ""
    // GitHub reports both the primary and the secondary rate limit as a 403
    // or 429.  Exhausting the primary limit sets x-ratelimit-remaining to 0;
    // the secondary limit only says so in the message.
    if ((status == 403 || status == 429) &&
            (_header(response, "X-RateLimit-Remaining") == "0" ||
             content.toLowerCase().contains("rate limit"))) {
        String reset = _header(response, "X-RateLimit-Reset")
        String resetAt = (reset ==~ /\d+/
                          ? new Date(reset.toLong() * 1000).format(
                              "yyyy-MM-dd HH:mm:ss Z")
                          : "unknown")
        throw new GithubRateLimitedException(
            "HTTP ${status} from ${url}: ${content}\n" +
            "(x-ratelimit-used: ${_header(response, 'X-RateLimit-Used')}, " +
            "x-ratelimit-limit: ${_header(response, 'X-RateLimit-Limit')}, " +
            "resets at: ${resetAt})")
    }
    throw new Exception("HTTP ${status} from ${url}: ${content}")
}

// Fetch a run's own status/conclusion plus the status/conclusion of each of
// its jobs.  Returns a map with `status`, `conclusion`, and `jobs` (a list of
// maps with `name`, `status`, and `conclusion`).  `conclusion` is null until
// the run or job completes.
//
// `cache` holds the ETags and the state from the previous call, and is
// updated in place.  We poll with conditional requests, so a poll where
// nothing changed costs no rate limit; see _conditionalGet.
def _fetchRunState(String repo, String runId, String githubToken,
                   Map cache) {
    def apiRun = "https://api.github.com/repos/${repo}/actions/runs/${runId}"

    def run = _conditionalGet("${apiRun}?exclude_pull_requests=true",
                              githubToken, cache.runEtag)
    if (run.status == 200) {
        cache.runEtag = run.etag
        cache.run = [status: run.body.status, conclusion: run.body.conclusion]
    }

    def jobsUrl = "${apiRun}/jobs?per_page=${JOBS_PER_PAGE}"
    def jobsPage = _conditionalGet(jobsUrl, githubToken, cache.jobsEtag)
    if (jobsPage.status == 200) {
        def jobs = jobsPage.body.jobs ?: []
        // We only keep an ETag for the first page.  When it changes, we
        // refetch the rest unconditionally; runs rarely have more than 100
        // jobs, so this almost never costs anything.
        int total = jobsPage.body.total_count ?: 0
        for (int page = 2; (page - 1) * JOBS_PER_PAGE < total; page++) {
            def more = _conditionalGet("${jobsUrl}&page=${page}",
                                       githubToken, null)
            jobs += (more.body.jobs ?: [])
        }
        cache.jobsEtag = jobsPage.etag
        cache.jobs = jobs.collect { job ->
            [name: job.name, status: job.status, conclusion: job.conclusion]
        }
    }

    return cache.run + [jobs: cache.jobs]
}

// Render a run's state as a header line plus one line per job.  This is both
// what we print and the value we diff against the previous poll, so it must
// not include anything that changes on its own (elapsed times, say) or we'd
// print every time around the loop.
String _renderRunState(String runId, def state) {
    String rendered = "GitHub Actions run " + runId + ": " + state.status
    if (state.conclusion) {
        rendered += " (" + state.conclusion + ")"
    }
    for (job in (state.jobs ?: [])) {
        // A finished job shows its conclusion (success/failure/...), one
        // still going shows its status (queued/in_progress).
        rendered += "\n  [" + (job.conclusion ?: job.status) + "] " + job.name
    }
    return rendered
}

// The jobs of a completed run that didn't succeed, as "name (conclusion)"
// strings, so a failure message says what broke and not just that something
// did.  Skipped jobs are normal (a matrix leg that wasn't needed), so they
// don't count as failures here.
def _failedJobs(def state) {
    def failed = []
    for (job in (state.jobs ?: [])) {
        if (job.conclusion && job.conclusion != "success"
                && job.conclusion != "skipped") {
            failed += "${job.name} (${job.conclusion})"
        }
    }
    return failed
}

// Wait for a GitHub Actions workflow run to complete.
// Blocks until the run finishes; fails the build if the run fails.
//
// We poll ourselves instead of using `gh run watch` because watch redraws the
// entire run -- every job, every few seconds -- which is what you want in a
// terminal that can overwrite itself, and thousands of near-identical lines
// in a Jenkins console log.  Instead we print the full state only when it
// differs from the last state we printed.
//
// If we're interrupted while waiting -- a user abort, buildmaster POSTing
// /stop, or the enclosing timeout firing -- we cancel the GitHub run before
// rethrowing, so it doesn't keep using runners (and posting to Slack) on
// behalf of a build that no longer exists.
def _wait(String repo, String runId, String githubToken) {
    echo("Waiting on GitHub Actions run ${runUrl(repo, runId)}")
    withEnv(["GITHUB_TOKEN=${githubToken}"]) {
        // `completed` is set once we've seen the run complete, so we never
        // try to cancel a run that's already done (e.g. if the abort lands
        // while we're reporting its failure).
        def runState = [completed: false]
        try {
            _pollUntilComplete(repo, runId, githubToken, runState)
        } catch (e) {
            // An abort usually reaches us as a FlowInterruptedException, but
            // one that lands mid-`sh` can surface as the command failing
            // instead; notify's watchdog marks the build ABORTED either way.
            def interrupted = (e instanceof FlowInterruptedException ||
                               currentBuild.result == "ABORTED")
            if (interrupted && !runState.completed) {
                _cancelRun(repo, runId)
            }
            throw e
        }
    }
}

// Cancel a GitHub Actions run.  Called while we're handling an interruption,
// so this must never throw: a failure to cancel is logged, and the caller
// goes on to rethrow the original interruption.  Expects GITHUB_TOKEN to be
// set in the environment, as it is within _wait.
//
// We usually get interrupted twice: an abort interrupts every branch of
// notify's `parallel`, and when its _watchdog branch then fails, failFast
// interrupts our branch again -- typically right as we're running `gh run
// cancel`.  So we retry a cancel attempt that throws.
def _cancelRun(String repo, String runId) {
    def status = null
    for (def attempt = 1; attempt <= CANCEL_ATTEMPTS; attempt++) {
        try {
            status = exec.statusOf(["gh", "run", "cancel", runId, "-R", repo])
            break
        } catch (e) {
            echo("Attempt ${attempt} of ${CANCEL_ATTEMPTS} to cancel GitHub " +
                 "Actions run ${runId} failed: ${e.getMessage()}")
        }
    }

    if (status == null) {
        echo("Gave up cancelling GitHub Actions run ${runUrl(repo, runId)}; " +
             "it may keep running.")
        return
    }

    // notify.log rethrows when the build is aborted (as it is here) if its
    // own logging fails, so guard it: the cancel has already happened.
    try {
        notify.log("Cancelled GitHub Actions run after Jenkins build was " +
                   "interrupted", [
            level: status == 0 ? "INFO" : "WARNING",
            repo: repo,
            run_id: runId,
            run_url: runUrl(repo, runId),
            gh_exit_status: status,
        ])
    } catch (e) {
        echo("Ran `gh run cancel` on ${runUrl(repo, runId)} (exit status " +
             "${status}), but failed to log it: ${e.getMessage()}")
    }
}

// The polling loop for _wait: returns once the run succeeds, and fails the
// build once it completes any other way.  Sets `runState.completed` as soon
// as we see the run complete, before we report on it.
def _pollUntilComplete(String repo, String runId, String githubToken,
                       Map runState) {
    String lastRendered = null
    def failures = 0
    // ETags and last-seen state, for _fetchRunState's conditional requests.
    def cache = [:]
    while (true) {
        def state = null
        try {
            state = _fetchRunState(repo, runId, githubToken, cache)
        } catch (FlowInterruptedException e) {
            // Don't treat an abort or timeout as a failed poll: the
            // build is being interrupted, so let _wait cancel the run.
            throw e
        } catch (GithubRateLimitedException e) {
            // Retrying won't help until the limit resets, which can take
            // up to an hour, so fail now and say why.  The run itself keeps
            // going on GitHub.
            notify.rethrowIfAborted(e)
            notify.fail("Rate limited by the GitHub API while polling " +
                        "GitHub Actions run " + runUrl(repo, runId) +
                        ".  The run keeps going on GitHub; check its result " +
                        "there.\n\n" + e.getMessage(), e)
        } catch (e) {
            notify.rethrowIfAborted(e)
            failures++
            if (failures >= MAX_POLL_FAILURES) {
                notify.fail("Gave up polling GitHub Actions run " +
                            runUrl(repo, runId) + " after ${failures} " +
                            "failed attempts:\n\n" + e.getMessage(), e)
            }
            echo("Failed to fetch the state of GitHub Actions run " +
                 "${runId} (attempt ${failures} of " +
                 "${MAX_POLL_FAILURES}), retrying: ${e.getMessage()}")
            sleep(POLL_INTERVAL_SECONDS)
            continue
        }
        failures = 0

        String rendered = _renderRunState(runId, state)
        if (rendered != lastRendered) {
            echo(rendered)
            lastRendered = rendered
        }

        if (state.status == "completed") {
            runState.completed = true
            if (state.conclusion == "success") {
                return
            }
            def failed = _failedJobs(state)
            notify.fail("GitHub Actions workflow ${state.conclusion}: " +
                        runUrl(repo, runId) +
                        (failed ? "\n\nFailed jobs:\n" + failed.join("\n")
                                : ""))
        }

        sleep(POLL_INTERVAL_SECONDS)
    }
}

// Dispatch a GitHub Actions workflow and wait for it to complete.
//
// args:
//   repo     - GitHub repo, e.g. "Khan/webapp"
//   workflow - Workflow filename, e.g. "webapp-test.yml"
//   ref      - Branch name to run the workflow on
//   inputs   - Map of string→string workflow inputs (optional)
def call(Map args) {
    dispatchAndWait(args)
}

// Dispatch a GitHub Actions workflow, wait for it to complete, and return the
// run ID.  Use this when the Jenkins job needs to fetch artifacts or other
// metadata after the workflow finishes.  Callers that want to show the run to
// a human (in Slack, say) can turn the run ID into a browser link with
// `runGithubAction.runUrl(repo, runId)`.
def dispatchAndWait(Map args) {
    def token = withSecrets.getGithubActionsToken();
    def runId = _dispatch(args + [token: token])
    _wait(args.repo, runId, token)
    return runId
}
