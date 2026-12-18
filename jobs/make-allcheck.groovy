// The pipeline job to run the full suite of webapp tests.
//
// This just calls the webapp-test job to do the running.

@Library("kautils")
// Classes we use, under jenkins-jobs/src/.
import org.khanacademy.Setup;
//import vars.notify


new Setup(steps

).addStringParam(
   "GIT_TAG",
   """The git tag or branch name to be used to select the github actions workflow.
If GIT_REVISION is a sha, leave this blank.""",
   "master"

).addStringParam(
   "GIT_REVISION",
   """The git commit-hash to run tests at, or a symbolic name referring
to such a commit-hash.""",
   "master"

).addBooleanParam(
   "FORCE",
   """If set, run the tests even if the database says that the tests
have already passed at this GIT_REVISION.""",
   false

).addCronSchedule(
   '0 2 * * 1-5'        // Run every weekday morning at 2am

).apply();

currentBuild.displayName = ("${currentBuild.displayName} " +
                            "(${params.GIT_REVISION})");

def runAllTests() {
    build(job: '../deploy/webapp-test',
          parameters: [
             string(name: 'GIT_REVISION', value: params.GIT_REVISION),
             string(name: 'GIT_TAG', value: params.GIT_TAG),
             string(name: 'BASE_REVISION', value: ""),
             string(name: 'SLACK_CHANNEL', value: "#infrastructure-platform"),
             booleanParam(name: 'FORCE', value: params.FORCE),
             string(name: 'NUM_WORKER_MACHINES', value: "6"),
             string(name: 'CLIENTS_PER_WORKER', value: "2"),
             booleanParam(name: 'USE_GITHUB_BRIDGE', value: true),
             // We don't want to spam the #infra-platform channel every time
             // the nightly test succeeds like it's supposed to.
             booleanParam(name: 'ONLY_POST_ON_ERROR', value: true),
          ]);
}

onMaster('5h') {
   // We want to notify that make-allcheck started, but don't need to
   // notify how it did because the sub-jobs will each notify
   // individually.
   // TODO(csilvers): remove onMaster(), and just allocate
   // the executor in the notify clean-up steps.
   notify([slack: [channel: '#infrastructure-platform', when: ['STARTED', 'ABORTED']]]) {
      // We need this only to get the secrets to send to slack/asana/etc
      // when there are failures.

      runAllTests();

   }
}
