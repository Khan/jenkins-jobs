// Pipeline job that creates a new dockerfile image for the publish-worker,
// and uploads it to our docker container-registry.
//
// If deploying it too, the job runs webapp's update-publish-worker script
// in phases, and if a test locale's snapshot changed on the new image it
// shows the diff and asks whether to proceed or roll back.

// The Jenkins "interrupt" exception: for failFast and user interrupt
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

@Library("kautils")
// Classes we use, under jenkins-jobs/src/.
import org.khanacademy.Setup;
// Vars we use, under jenkins-jobs/vars/.  This is just for documentation.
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
).apply();

currentBuild.displayName = "${currentBuild.displayName} (${params.GIT_REVISION})";

// Where we build the update script to, relative to the webapp checkout.
// `go run` would exit 1 whatever the script's own exit status, and we need
// to tell SNAPSHOT_CHANGED_EXIT_CODE apart from a failure.
UPDATE_BINARY = "genfiles/update-publish-worker";
// The exit status of `verify` when the snapshot changed, as opposed to the
// script failing.  Keep in sync with snapshotChangedExitCode in
// webapp's services/content-editing/cmd/update-publish-worker/main.go.
SNAPSHOT_CHANGED_EXIT_CODE = 3;

PUBLISH_DOCS = "https://khanacademy.atlassian.net/wiki/spaces/CP/pages/299204611/Publish+Process+Technical+Documentation";

// The locales to test the new image with, in ascending order of importance.
TEST_LOCALES = ["lol", "nb", "es", "en"];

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

    def publishVersion = null;
    dir("webapp") {
        if (params.VALIDATE_COMMIT) {
            sh("services/content-editing/publish/tools/validate_commit_for_publish.sh");
        }
        def buildOutput = exec.outputOf(["env", "ZND_NAME=${params.ZND_NAME}", "services/content-editing/publish/tools/build_publish_image.sh"]);
        echo("For how to use this image, see");
        echo("https://khanacademy.atlassian.net/wiki/spaces/CP/pages/299204611/Publish+Process+Technical+Documentation");

        // Handle input with graceful abort handling
        def shouldDeploy = false;
        try {
            // If they say 'no' to this, it aborts the rest of the job.
            // If they say 'yes', then control flow continues.
            input("Deploy to production?");
            shouldDeploy = true;
        } catch (FlowInterruptedException e) {
            echo("Deploy to production was cancelled by user.");
            echo("Image was built successfully but not deployed to production.");
            return; // Exit gracefully without deploying
        }

        if (!shouldDeploy) {
            return; // This shouldn't happen, but just in case
        }

        def matcher = (buildOutput =~ /export PUBLISH_VERSION=([\w.-]+)/);
        publishVersion = matcher ? matcher[0][1] : null;
        matcher = null;
        if (!publishVersion) {
            notify.fail("Could not extract PUBLISH_VERSION from build_publish_image.sh output");
        }

        def deployerEmail = params.DEPLOYER_EMAIL;
        if (!deployerEmail || !deployerEmail.endsWith("@khanacademy.org")) {
            notify.fail("Could not determine a valid deployer email. DEPLOYER_EMAIL is missing or is a @khanacademy.org address: ${deployerEmail}");
        }
    }
    return publishVersion;
}

// Run one phase of the update script, in the webapp dir, and return its
// exit status.  buildImage() must have set PUBLISH_VERSION and checked
// DEPLOYER_EMAIL by then.
def updateScript(subcommand, extraArgs) {
    def cmd = [UPDATE_BINARY, subcommand,
               "--yes-really-update-publish-worker-in-production",
               "--publish-image-version=${PUBLISH_VERSION}",
               "--deployer-email=${params.DEPLOYER_EMAIL}"] + extraArgs;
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

def prepare() {
    dir("webapp") {
        exec(["go", "build", "-o", UPDATE_BINARY,
              "services/content-editing/cmd/update-publish-worker/main.go"]);
    }
    mustUpdateScript("prepare", [
        "--publish-image-version-including-master",
        "--test-locales"] + TEST_LOCALES);
}

// Queue an empty publish for `locale` on the new image and compare it with
// the "before" one.  If the snapshot changed, show the diff and ask whether
// to go on or roll back; if the publish itself failed, ask whether to roll
// back.
def verifyLocale(locale) {
    def rc = updateScript("verify", ["--locale=${locale}"]);
    if (rc == 0) {
        return;
    }

    def message;
    def choices;
    // A failed publish may still be queued (e.g. the new image crashed on
    // it); only the restored containers can run it, so don't wait for it.
    def rollbackArgs = ["--skip-queue-wait"];
    if (rc == SNAPSHOT_CHANGED_EXIT_CODE) {
        rollbackArgs = [];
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
        mustUpdateScript("rollback", rollbackArgs);
        // The verify publishes went live on the new worker.
        def published = TEST_LOCALES.take(TEST_LOCALES.indexOf(locale) + 1).join(", ");
        notify.fail("Rolled back to the previous publish worker after verifying " +
                    "${locale}; publish is enabled again.  The new worker " +
                    "published ${published} while it was live, so you may want " +
                    "to re-publish those locales.");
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
        stage("Building image") {
            PUBLISH_VERSION = buildImage();
        }
        if (!PUBLISH_VERSION) {
            return;
        }
        stage("Preparing publish worker") {
            prepare();
        }
        for (def locale in TEST_LOCALES) {
            stage("Verifying ${locale}") {
                verifyLocale(locale);
            }
        }
        stage("Enabling publish") {
            mustUpdateScript("finish", []);
        }
        echo("For additional information about the publish worker deploy script, see");
        echo("https://khanacademy.atlassian.net/wiki/spaces/CP/pages/3566764137/Publish+Worker+Automated+Deploy");
    }
}
