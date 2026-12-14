// Pipeline job that creates a new dockerfile image for the publish-worker,
// uploads it to our docker container-registry, and (optionally) deploys
// it to the publish-worker VM.
//
// The deploy runs webapp's update-publish-worker script in phases:
// `prepare` disables publish, queues "before" empty publishes on the old
// image and swaps the containers to the new one; then for each test
// locale, `verify` queues an empty publish on the new image and compares
// the two snapshots.  If a snapshot changed, the diff is printed in the
// console (via publish-git) and the job asks whether the change was
// expected: proceed to the next locale, or roll back to the previous
// containers.  Once every locale is verified, `finish` re-enables publish.

// The Jenkins "interrupt" exception: for failFast and user interrupt
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

@Library("kautils")
// Classes we use, under jenkins-jobs/src/.
import org.khanacademy.Setup;
// Vars we use, under jenkins-jobs/vars/.  This is just for documentation.
//import vars.exec
//import vars.kaGit
//import vars.notify
//import vars.onWorker


new Setup(steps

).addStringParam(
    "GIT_REVISION",
    """The name of a webapp branch to use when building the docker image.
Most of the time master (the default) is the correct choice. But it can
be any commit that is "later" than the one for the last publish worker.""",
    "master"

).addStringParam(
    "ZND_NAME",
    """If you specified the commit of a znd in GIT_REVISION, put the
znd's name here.  It will be appended to the docker image name, to
indicate that this image does not derive from prod.""",
    ""

).addBooleanParam(
    "VALIDATE_COMMIT",
    """If set, check that this commit is safe to publish.  <b>UNSET
WITH CAUTION!</b> -- only for situations where you are overwriting
someone else's publish-deploy on purpose.""",
    true

).addStringParam(
    "DEPLOYER_EMAIL",
    """Your @khanacademy.org email address is required if deploying the newly built publish-worker image to production.""",
    ""

).addStringParam(
    "TEST_LOCALES",
    """Comma-separated KA locales to test the new image with, in order.  Each
gets an empty publish before and after the update, and the two snapshots
are compared.  If a snapshot changed, the job shows the diff and asks
whether to proceed.""",
    "lol,nb,es,en"
).apply();

currentBuild.displayName = "${currentBuild.displayName} (${params.GIT_REVISION})";

UPDATE_SCRIPT = "services/content-editing/cmd/update-publish-worker/main.go";
// Where we build the update script to.  `go run` would exit 1 whatever the
// script's own exit status, and we need to tell SNAPSHOT_CHANGED_EXIT_CODE
// apart from a failure.
UPDATE_BINARY = "genfiles/update-publish-worker";
// Paths are relative to the webapp checkout.
STATE_FILE = "genfiles/update-publish-worker-state.json";
DIFF_DIR = "genfiles/update-publish-worker-diffs";
// The exit status of `verify` when the snapshot changed, as opposed to the
// script failing.  Keep in sync with snapshotChangedExitCode in
// webapp's services/content-editing/cmd/update-publish-worker/main.go.
SNAPSHOT_CHANGED_EXIT_CODE = 3;

PUBLISH_DOCS = "https://khanacademy.atlassian.net/wiki/spaces/CP/pages/299204611/Publish+Process+Technical+Documentation";

def setupWebapp() {
    withTimeout('1h') {
        kaGit.safeSyncToOrigin("git@github.com:Khan/webapp",
            params.GIT_REVISION);
    }
}

// Build the image, and return its version, or null if the user chose not
// to deploy it.
def buildImage() {
    // Prune docker images before building if under 1.5GB of disk space.
    sh('[ $(df -BM --output=avail . | tr -cd 0-9) -gt 1500 ] || docker image prune -af');

    def buildOutput;
    dir("webapp") {
        if (params.VALIDATE_COMMIT) {
            sh("services/content-editing/publish/tools/validate_commit_for_publish.sh");
        }
        buildOutput = exec.outputOf(["env", "ZND_NAME=${params.ZND_NAME}", "services/content-editing/publish/tools/build_publish_image.sh"]);
    }
    echo("For how to use this image, see");
    echo(PUBLISH_DOCS);

    def matcher = (buildOutput =~ /export PUBLISH_VERSION=([\w.-]+)/);
    def publishVersion = matcher ? matcher[0][1] : null;
    matcher = null;

    echo("Before proceeding, check that the publish queue is quiet at");
    echo("https://www.khanacademy.org/devadmin/publish");
    echo("Proceeding disables publish: let #content-kitchen and #international know.");
    try {
        // If they say 'no' to this, it aborts the rest of the job.
        // If they say 'yes', then control flow continues.
        input("Deploy ${publishVersion ?: 'this image'} to production?");
    } catch (FlowInterruptedException e) {
        echo("Deploy to production was cancelled by user.");
        echo("Image was built successfully but not deployed to production.");
        return null;
    }

    if (!publishVersion) {
        notify.fail("Could not extract PUBLISH_VERSION from build_publish_image.sh output");
    }
    return publishVersion;
}

def deployerEmail() {
    def deployerEmail = params.DEPLOYER_EMAIL;
    if (!deployerEmail || !deployerEmail.endsWith("@khanacademy.org")) {
        notify.fail("Could not determine a valid deployer email. DEPLOYER_EMAIL is missing or is a @khanacademy.org address: ${deployerEmail}");
    }
    return deployerEmail;
}

def testLocales() {
    def locales = params.TEST_LOCALES.split(",").collect { it.trim() }.findAll { it };
    if (!locales) {
        notify.fail("TEST_LOCALES must name at least one locale");
    }
    return locales;
}

// Run one phase of the update script, in the webapp dir, and return its
// exit status.
def updateScript(subcommand, extraArgs) {
    def cmd = [UPDATE_BINARY, subcommand,
               "--state-file=${STATE_FILE}",
               "--yes-really-update-publish-worker-in-production"] + extraArgs;
    return dir("webapp") {
        ansiColor('xterm') {
            return exec.statusOf(cmd);
        }
    };
}

def mustUpdateScript(subcommand, extraArgs) {
    def rc = updateScript(subcommand, extraArgs);
    if (rc != 0) {
        notify.fail("update-publish-worker ${subcommand} failed with exit code ${rc}");
    }
}

def prepare(publishVersion) {
    dir("webapp") {
        exec(["go", "build", "-o", UPDATE_BINARY, UPDATE_SCRIPT]);
        sh("rm -rf ${exec.shellEscape(DIFF_DIR)}");
    }
    mustUpdateScript("prepare", [
        "--publish-image-version=${publishVersion}",
        "--publish-image-version-including-master",
        "--deployer-email=${deployerEmail()}",
        "--test-locales"] + testLocales());
}

// Queue an empty publish for `locale` on the new image and compare it with
// the "before" one.  If the snapshot changed, show the diff and ask whether
// to go on or roll back; if the publish itself failed, ask whether to roll
// back.
def verifyLocale(locale) {
    def rc = updateScript("verify", ["--locale=${locale}", "--diff-dir=${DIFF_DIR}"]);
    if (rc == 0) {
        return;
    }

    def message;
    def choices;
    if (rc == SNAPSHOT_CHANGED_EXIT_CODE) {
        // Keep the full diff around even when it was too long for the console.
        dir("webapp") {
            archiveArtifacts(artifacts: "${DIFF_DIR}/${locale}.tar.gz",
                             allowEmptyArchive: true);
        }
        echo("NOTE: You may need to refresh this browser tab to see proper diff colorization");
        message = ("The ${locale} snapshot changed with the new publish " +
                   "worker; see the diff above.  Were these changes expected?");
        choices = "Proceed: the diff is expected\nRoll back to the previous publish worker";
    } else {
        message = ("Verifying the ${locale} publish failed (exit code ${rc}); " +
                   "see the output above.  Publish is still disabled and the " +
                   "new publish worker is still running.");
        choices = "Roll back to the previous publish worker\nLeave the new publish worker running and fail";
    }

    def answer;
    try {
        answer = input(
            message: message,
            parameters: [choice(
                name: "ACTION",
                choices: choices,
                description: ("Rolling back stops the new containers, restarts the " +
                              "previous ones and re-enables publish.  Locales verified " +
                              "so far keep the content version the new worker published.")
            )]);
    } catch (FlowInterruptedException e) {
        echo("Aborted while reviewing ${locale}.  Publish is still " +
             "disabled and the new publish worker is still running: re-run " +
             "this job, or see the rollback procedure in ${PUBLISH_DOCS}");
        throw e;
    }

    if (answer.startsWith("Roll back")) {
        echo("Rolling back to the previous publish worker...");
        mustUpdateScript("rollback", []);
        notify.fail("Rolled back to the previous publish worker after verifying " +
                    "${locale}.  Publish is enabled again: let #content-kitchen " +
                    "and #international know.");
    } else if (answer.startsWith("Proceed")) {
        echo("Proceeding: the ${locale} snapshot diff was accepted.");
    } else {
        notify.fail("Verifying the ${locale} publish failed.  Publish is still " +
                    "disabled and the new publish worker is still running: see " +
                    "the rollback procedure in ${PUBLISH_DOCS}");
    }
}

onWorker("build-worker", "4h") {
    notify([slack: [channel: '#ctl-eng', when: ['SUCCESS', 'FAILURE', 'ABORTED', 'UNSTABLE']]]) {
        stage("Initializing webapp") {
            setupWebapp();
        }
        def publishVersion;
        stage("Building image") {
            publishVersion = buildImage();
        }
        if (!publishVersion) {
            return;
        }
        stage("Preparing publish worker") {
            prepare(publishVersion);
        }
        for (def locale in testLocales()) {
            stage("Verifying ${locale}") {
                verifyLocale(locale);
            }
        }
        stage("Enabling publish") {
            mustUpdateScript("finish", []);
        }
        echo("Publish is enabled again: let #content-kitchen and #international know.");
        echo("For additional information about the publish worker deploy script, see");
        echo("https://khanacademy.atlassian.net/wiki/spaces/CP/pages/3566764137/Publish+Worker+Automated+Deploy");
    }
}
