pipeline {

    agent none

    options {
        disableConcurrentBuilds(abortPrevious: true)
    }

    stages {

        stage('Build') {

            steps {

                script {

                    // The tests of the cell run in 2 groups (jenkins/windows-test-groups.json), each on an agent of
                    // its own, so that each run takes about half as long as one run of all the tests.
                    def groups = 2
                    def branches = [:]

                    for (int g = 1; g <= groups; g++) {

                        def group = g

                        branches["group ${group}"] = {
                            runOnAvailableWindowsAgent(
                                platform: 'windows',
                                javaVersion: '17',
                                runtime: 'ol',
                                group: group,
                                groups: groups
                            )
                        }
                    }

                    parallel branches
                }
            }
        }
    }
}

// Runs the build on an online Windows agent that no other ci.gradle or ci.maven build is using. The Windows builds
// share fixed ports (9080 and others), ~/.gradle and the disk, so two of them on one machine fail and run very slowly.
// Two locks are taken per agent: ci-gradle-agent-<node> (serialises the ci.gradle cells) and ci-maven-agent-<node>
// (the lock name ci.maven uses, so that ci.maven skips an agent held here and this build skips an agent held there).
// If ci.maven renames its lock, only the second protection is lost. The locks are taken per agent, so more agents
// brought online are used automatically. Waiting happens without holding an executor, and outside the build
// timeout in buildPipeline.groovy.
// This block must stay identical in the four jenkins/Jenkinsfile.windows.* files.
def runOnAvailableWindowsAgent(Map config) {
    def started = false

    timeout(time: 16, unit: 'HOURS') {

        while (!started) {

            for (agentName in nodesByLabel(label: 'common-components-windows', offline: false)) {

                if (started) {
                    break
                }

                def candidate = agentName

                lock(resource: "ci-gradle-agent-${candidate}", skipIfLocked: true) {

                    lock(resource: "ci-maven-agent-${candidate}", skipIfLocked: true) {

                        started = true

                        node(candidate) {

                            checkout scm

                            load('jenkins/buildPipeline.groovy').run(config)
                        }
                    }
                }
            }

            if (!started) {
                echo 'All Windows agents are in use by other ci.gradle or ci.maven builds; retrying in 30s'
                sleep(time: 30, unit: 'SECONDS')
            }
        }
    }
}
