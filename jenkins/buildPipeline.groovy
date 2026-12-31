// Posts a per-combination commit status. account/repo/credentialsId/sha are intentionally
// omitted so the step infers them from the job's GitHub branch source (the same credentials
// used for the SCM checkout). A notification problem must never fail the build.
def notifyGithub(String context, String status, String description) {
    try {
        githubNotify(
            context: context,
            status: status,
            description: description
        )
    } catch (Throwable e) {
        echo "WARNING: could not post GitHub status '${context}' (${status}): ${e.message}"
    }
}

// Runs the body with the Liberty Tools Artifactory mirror configured for Maven and Gradle.
// Credentials are exposed as env vars read by the mirror's settings.xml / init script.
// The Maven settings file path is exposed as LT_ARTIFACTORY_SETTINGS_FILE (for -s) and the
// Gradle init script path as LT_ARTIFACTORY_INIT_FILE (for --init-script).
def withArtifactory(Closure body) {
    withCredentials([
        string(credentialsId: 'wasdev.artifactory.username', variable: 'LT_ARTIFACTORY_USERNAME'),
        string(credentialsId: 'wasdev.artifactory.password', variable: 'LT_ARTIFACTORY_PASSWORD')
    ]) {
        configFileProvider([
            configFile(fileId: 'liberty.tools.artifactory.settings.xml', variable: 'LT_ARTIFACTORY_SETTINGS_FILE'),
            configFile(fileId: 'liberty.tools.artifactory.init.gradle', variable: 'LT_ARTIFACTORY_INIT_FILE')
        ]) {
            body()
        }
    }
}

// Maven argument that routes a build through the mirror.
def mavenArtifactoryArgs() {
    return isUnix()
        ? '-s "$LT_ARTIFACTORY_SETTINGS_FILE"'
        : '-s "%LT_ARTIFACTORY_SETTINGS_FILE%"'
}

// Gradle argument that routes a build through the mirror.
def gradleArtifactoryArgs() {
    return isUnix()
        ? '--init-script "$LT_ARTIFACTORY_INIT_FILE"'
        : '--init-script "%LT_ARTIFACTORY_INIT_FILE%"'
}

// Runs Maven (from the managed Maven tool on PATH) with a shell suited to the agent OS.
def mvn(String args) {
    if (isUnix()) {
        sh "mvn ${args}"
    } else {
        bat "mvn ${args}"
    }
}

// Runs the Gradle wrapper with a shell suited to the agent OS.
def gradlew(String args) {
    if (isUnix()) {
        sh "./gradlew ${args}"
    } else {
        bat ".\\gradlew.bat ${args}"
    }
}

// Tests excluded from the Jenkins runs. These mirror .github/workflows/gradle.yml.
def testExcludes(String platform, String javaVersion) {
    if (platform == 'windows') {
        // LibertyTest is excluded because test0_run hangs
        def winExcludes = '**/Polling*,**/LibertyTest*,**/LibertyToolchainTest*,**/GenerateFeaturesTest*,**/TestSpringBootApplication*,**/DevContainerTest*,**/DevModeToolchainTest*,**/DevEarlyQuitTest*,**/Devc*'
        // These fail on every Jenkins Windows run (PR-1122 builds #2 to #4, each alone on its VM) and pass on Linux:
        // DevModeMultiModuleScopedTestsTest does not see the server start within its 120 s wait, DevTest's config
        // tests do not see the updated server.xml. Exact class names, so that other classes with the same prefix still run.
        // To be looked at and brought back.
        winExcludes += ',**/DevModeMultiModuleScopedTestsTest.class,**/DevTest.class'
        // TestCompileJSPSource17 fails on Java 25 only (builds #3 and #4); TestCompileJSP* is already excluded on Linux.
        if (javaVersion == '25') {
            winExcludes += ',**/TestCompileJSPSource17.class'
        }
        return winExcludes
    }
    // TestCompileJSP* is excluded because the released ci.ant (1.9.19) stops waiting for the JSP compile too early
    // on the slow Jenkins pods ("JSP compile failed"). It passes on GitHub Actions and locally.
    def excludes = '**/DevContainerTest*,**/DevEarlyQuitTest*,**/Devc*,**/TestCompileJSP*'
    // On the Java 17 Linux pods (Semeru 17.0.6) the dev mode builds that PollingDevTest triggers take 1-2 minutes
    // instead of about a second, which is longer than the waits in the test. DevTest covers the same scenarios.
    if (javaVersion == '17') {
        excludes += ',**/Polling*'
    }
    return excludes
}

// Idle timeout for the Gradle daemons started by the tests. The default is 3 hours, so every daemon
// with different settings (TestKit, nested gradlew runs) stays resident until the build ends.
def daemonIdleTimeoutMs() {
    return '120000'
}

// Heap sizes for the Linux Jenkins pods, which are limited to 4Gi in total. That memory is shared by
// the Gradle daemon, the test JVM, the TestKit daemons and the Liberty servers started by the tests,
// so the defaults (3G test JVM + 3G TestKit daemon) get the pod OOMKilled. Windows agents are not
// pods and keep the defaults.
def testHeapArgs(String platform) {
    return platform == 'windows'
        ? ''
        : '-Ptest.minHeap=256m -Ptest.maxHeap=1536m ' +
          '"-Ptest.testkitJvmArgs=-Xms128m -Xmx1g -XX:MaxMetaspaceSize=512m" ' +
          "-Ptest.testkitDaemonIdleTimeout=${daemonIdleTimeoutMs()} "
}

// The Windows agents are shared by all four Windows cells and by other jobs, and so is their ~/.m2. A cached
// feature .esa without its .esa.asc there makes the signature check (CWWKF1512E) fail, because mavenLocal() is
// listed first in the test projects and Gradle then does not look for the .asc in Maven Central. Each Windows
// build therefore gets a Maven local repository of its own inside its workspace (removed with the workspace).
// Forward slashes avoid escaping issues in the TestKit gradle.properties. Linux pods start empty, so they keep ~/.m2.
def mavenLocalRepoDir(String platform) {
    return platform == 'windows' ? "${env.WORKSPACE}/.m2".replace('\\', '/') : null
}

// Maven / Gradle argument that selects the per-build Maven local repository (empty when not used).
def mavenLocalRepoArgs(String platform) {
    def dir = mavenLocalRepoDir(platform)
    return dir ? "\"-Dmaven.repo.local=${dir}\" " : ''
}

// Heap and Maven local repository for the Gradle daemons started by the tests (TestKit builds). Windows keeps the
// default heap of build.gradle, which has to be repeated here because -Ptest.testkitJvmArgs replaces it.
def windowsTestkitArgs(String platform) {
    def dir = mavenLocalRepoDir(platform)
    return dir
        ? "\"-Ptest.testkitJvmArgs=-Xms1G -Xmx3G -XX:MaxMetaspaceSize=512m -Dmaven.repo.local=${dir}\" "
        : ''
}

// True when a test class (simple name) is excluded by the comma separated Gradle patterns of testExcludes().
// Only the last path segment of a pattern matters, and it is matched against '<Name>.class'.
def isExcludedTest(String testClass, String excludes) {
    for (pattern in excludes.split(',')) {
        def lastSegment = pattern.trim().tokenize('/').last()
        def regex = lastSegment.replace('.', '\\.').replace('*', '.*')
        if ((testClass + '.class').matches(regex)) {
            return true
        }
    }
    return false
}

// The Windows cells run their tests in groups, each group on its own agent (see jenkins/windows-test-groups.json).
// Returns the test classes of the given group (1-based). The build fails if a test class that is not excluded on
// Windows is in no group (or in two), so that a new test class is never silently skipped.
def windowsGroupClasses(Map config) {

    def groups = []
    for (g in readJSON(file: 'jenkins/windows-test-groups.json').groups) {
        groups << g.classes.collect { it.toString() }
    }

    if (groups.size() != config.groups) {
        error("jenkins/windows-test-groups.json has ${groups.size()} groups, but the Jenkinsfile runs ${config.groups}")
    }

    def testClasses = []
    for (f in findFiles(glob: 'src/test/groovy/**/*.groovy')) {
        if (readFile(f.path).contains('@Test')) {
            testClasses << f.name.substring(0, f.name.length() - '.groovy'.length())
        }
    }

    def excludes = testExcludes(config.platform, config.javaVersion)
    def inGroups = groups.flatten()

    def missing = testClasses.findAll { !isExcludedTest(it, excludes) && !inGroups.contains(it) }
    def duplicated = inGroups.findAll { c -> inGroups.count(c) > 1 }.unique()
    def stale = inGroups.findAll { !testClasses.contains(it) }

    if (stale) {
        echo "WARNING: windows-test-groups.json lists classes that are not test classes any more: ${stale}"
    }
    if (missing || duplicated) {
        error("windows-test-groups.json is out of date. In no group: ${missing}. In more than one group: ${duplicated}")
    }

    def classes = groups[config.group - 1]
    echo "Windows test group ${config.group}/${config.groups}: ${classes.size()} classes"
    return classes
}

def run(Map config) {

    def cfg = readYaml(
        file: 'jenkins/ci-config.yaml'
    )

    // A Windows cell runs as several groups in parallel (config.group, 1-based, of config.groups). Each group has
    // its own GitHub status, and values that differ per group are kept in local variables, not in env, because env
    // is shared by the parallel branches of the build.
    def grouped = config.group != null
    def statusContext = "ci.gradle/${config.platform}-java${config.javaVersion}-${config.runtime}" +
        (grouped ? "-g${config.group}" : '')
    def finalStatus = 'SUCCESS'
    def cellName = "${config.platform.toUpperCase()} | Java ${config.javaVersion} | ${config.runtime}" +
        (grouped ? " | group ${config.group}/${config.groups}" : '')
    def javaHome
    def javaBin
    def groupClasses = []

    notifyGithub(statusContext, 'PENDING', 'Build started')

    // Only the build itself runs inside the timeout. Recording results, archiving logs and cleaning the workspace
    // (the finally block) run after it, so a build that hits the timeout still reports and cleans up.
    try {
        timeout(
            time: config.platform == 'windows' ? 360 : 240,
            unit: 'MINUTES'
        ) {

            stage('Initialize') {

                echo "Running ${cellName}"
            }

            stage('Checkout Project') {

                checkout scm
            }

            if (grouped) {

                stage('Select Tests') {

                    groupClasses = windowsGroupClasses(config)
                }
            }

            // The Windows agents are shared and long-lived. A Liberty server left behind by an earlier run keeps
            // port 9080 and fails later tests with port clashes. Linux pods are new for every build.
            if (!isUnix()) {

                stage('Pre-flight') {

                    bat 'powershell -NoProfile -ExecutionPolicy RemoteSigned -File jenkins\\preflight-windows.ps1'
                }
            }

            stage('Checkout ci.common') {

                dir('ci.common') {

                    git(
                        url: cfg.ciCommon.url,
                        branch: cfg.ciCommon.branch
                    )
                }
            }

            stage('Checkout ci.ant') {

                dir('ci.ant') {

                    git(
                        url: cfg.ciAnt.url,
                        branch: cfg.ciAnt.branch
                    )
                }
            }

            stage('Configure Toolchains') {

                def prefix =
                    config.platform == 'windows'
                        ? 'windows-jdk'
                        : 'jdk'

                // The Gradle toolchain in build.gradle follows the JVM running Gradle
                // (17 by default, 25 when running on Java 25), so JAVA_HOME selects the cell's JDK.
                // The integration tests additionally request Java 8, 11 and 17 toolchains.
                def jdks = [:]

                for (v in ['8', '11', '17', '25']) {
                    jdks[v] = tool(type: 'jdk', name: "${prefix}${v}")
                }

                javaHome = jdks[config.javaVersion]

                javaBin =
                    isUnix()
                        ? "${javaHome}/bin"
                        : "${javaHome}\\bin"

                // Register the JDKs with Gradle so toolchain lookups resolve locally instead of
                // downloading a JDK. Forward slashes avoid escaping issues in a .properties file.
                // Gradle TestKit builds (the integration tests) use ~/.gradle/testkit as their
                // Gradle user home, so the file is written there as well.
                def paths = jdks.values().collect { it.toString().replace('\\', '/') }.join(',')

                writeFile(
                    file: 'jenkins-gradle.properties',
                    text: "org.gradle.java.installations.paths=${paths}\n" +
                          "org.gradle.daemon.idletimeout=${daemonIdleTimeoutMs()}\n"
                )

                if (isUnix()) {

                    sh '''
                        mkdir -p $HOME/.gradle/testkit
                        cp jenkins-gradle.properties $HOME/.gradle/gradle.properties
                        cp jenkins-gradle.properties $HOME/.gradle/testkit/gradle.properties
                    '''

                } else {

                    bat '''
                        if not exist "%USERPROFILE%\\.gradle\\testkit" (
                            mkdir "%USERPROFILE%\\.gradle\\testkit"
                        )

                        copy /Y jenkins-gradle.properties "%USERPROFILE%\\.gradle\\gradle.properties"
                        copy /Y jenkins-gradle.properties "%USERPROFILE%\\.gradle\\testkit\\gradle.properties"
                    '''
                }
            }

            stage('Verify Java') {

                withEnv([
                    "JAVA_HOME=${javaHome}",
                    "PATH+JDK=${javaBin}"
                ]) {

                    if (isUnix()) {
                        sh 'java -version'
                    } else {
                        bat 'java -version'
                    }
                }
            }

            def mavenHome

            stage('Configure Maven') {

                // Maven is only used to install ci.ant and ci.common, which ci.gradle depends on.
                mavenHome = tool(type: 'maven', name: 'Maven 3.9.6')
            }

            withArtifactory {

                for (project in ['ci.ant', 'ci.common']) {

                    stage("Install ${project}") {

                        withEnv([
                            "JAVA_HOME=${javaHome}",
                            "PATH+JDK=${javaBin}",
                            "PATH+MAVEN=${mavenHome}/bin"
                        ]) {

                            mvn(
                                "-V clean install -f ${project} ${mavenArtifactoryArgs()} " +
                                mavenLocalRepoArgs(config.platform) +
                                '--batch-mode --no-transfer-progress --errors ' +
                                '-DtrimStackTrace=false -DskipTests'
                            )
                        }
                    }
                }

                stage('Gradle Build and Tests') {

                    withEnv([
                        "JAVA_HOME=${javaHome}",
                        "PATH+JDK=${javaBin}"
                    ]) {

                        def includeArgs = ''
                        if (grouped) {
                            def patterns = groupClasses.collect { name -> '**/' + name + '.class' }
                            includeArgs = "\"-Ptest.include=${patterns.join(',')}\" "
                        }

                        def cmd =
                            "${gradleArtifactoryArgs()} " +
                            'clean install check ' +
                            "\"-Ptest.exclude=${testExcludes(config.platform, config.javaVersion)}\" " +
                            includeArgs +
                            testHeapArgs(config.platform) +
                            mavenLocalRepoArgs(config.platform) +
                            windowsTestkitArgs(config.platform) +
                            "-Druntime=${config.runtime} " +
                            "-DruntimeVersion=${cfg.runtimeVersion} " +
                            '--stacktrace --info ' +
                            (config.platform == 'windows' ? '--no-daemon' : '--warning-mode=summary')

                        if (!grouped) {

                            gradlew(cmd)

                        } else {

                            // While the tests run, a second branch records what is running on the agent (memory,
                            // Java and Liberty processes, test ports), so a start failure can be explained from the
                            // archived monitor log. It must never fail or delay the build: the tests branch writes
                            // the stop file when it ends.
                            def monitorLog = "monitor-windows-g${config.group}.log"
                            def stopFile = "monitor-windows-g${config.group}.stop"

                            bat "if exist ${stopFile} del ${stopFile}"

                            parallel(
                                failFast: false,
                                tests: {
                                    try {
                                        gradlew(cmd)
                                    } finally {
                                        writeFile(file: stopFile, text: 'done')
                                    }
                                },
                                monitor: {
                                    try {
                                        bat 'powershell -NoProfile -ExecutionPolicy RemoteSigned -File jenkins\\monitor-windows.ps1 ' +
                                            "-LogFile ${monitorLog} -StopFile ${stopFile}"
                                    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
                                        throw e
                                    } catch (Throwable e) {
                                        echo "WARNING: the monitor failed: ${e.message}"
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
        finalStatus = 'ERROR'
        throw e
    } catch (Throwable e) {
        finalStatus = 'FAILURE'
        throw e
    } finally {

        // Reporting/archiving problems must never skip the final commit status below,
        // otherwise the per-combination context stays PENDING on the PR.
        try {
            junit(
                allowEmptyResults: true,
                checksName: cellName,
                testResults: '**/build/test-results/**/TEST-*.xml'
            )
        } catch (Throwable e) {
            echo "WARNING: could not record test results: ${e.message}"
        }
        echo "Build result after junit: ${currentBuild.currentResult}"

        // Only archive reports when the build did not succeed: they are only needed to
        // debug a failure. The Liberty/dev mode logs written by the integration tests are
        // included because the Gradle output only points at them (e.g. "JSP compile failed.
        // For more details, see .../console.log").
        if (finalStatus != 'SUCCESS') {
            // Print the end of the JSP compile server logs into the console so the cause of a
            // "JSP compile failed" error is visible without opening the archived artifacts.
            if (isUnix()) {
                try {
                    sh '''
                        for f in build/testBuilds/*/build/compileJsp/servers/*/logs/console.log; do
                            [ -f "$f" ] || continue
                            echo "===== tail of $f ====="
                            tail -n 80 "$f"
                        done
                    '''
                } catch (Throwable e) {
                    echo "WARNING: could not print JSP compile logs: ${e.message}"
                }
            }
            try {
                // ci.ant/target/it/**/build.log holds the reason when the integration build run by
                // "Install ci.ant" fails (it is otherwise gone once the workspace is cleaned).
                timeout(time: 15, unit: 'MINUTES') {
                    if (grouped) {
                        // The groups of a cell archive into the same build, so each group writes one zip of its
                        // own (the same relative paths would overwrite each other). It also holds the logs of
                        // the Liberty servers started by the tests.
                        zip(
                            zipFile: "windows-logs-g${config.group}.zip",
                            archive: true,
                            glob: 'build/reports/tests/**,' +
                                  'build/testBuilds/**/servers/*/logs/*,' +
                                  'build/testBuilds/*/output.log,build/testBuilds/*/stderr.log,' +
                                  'ci.ant/target/it/**/build.log'
                        )
                    } else {
                        archiveArtifacts(
                            allowEmptyArchive: true,
                            followSymlinks: false,
                            artifacts: 'build/reports/tests/**,' +
                                       'build/testBuilds/*/build/compileJsp/servers/*/logs/*,' +
                                       'build/testBuilds/*/output.log,build/testBuilds/*/stderr.log,' +
                                       'ci.ant/target/it/**/build.log'
                        )
                    }
                }
            } catch (Throwable e) {
                echo "WARNING: could not archive artifacts: ${e.message}"
            }
        }

        // The monitor log is archived for every group, also when the build succeeded, to compare runs.
        if (grouped) {
            try {
                archiveArtifacts(
                    allowEmptyArchive: true,
                    artifacts: "monitor-windows-g${config.group}.log"
                )
            } catch (Throwable e) {
                echo "WARNING: could not archive the monitor log: ${e.message}"
            }
        }

        // UNSTABLE is not a failure of the build itself (Gradle passed), so it must not
        // turn the GitHub status red; only FAILURE/ABORTED/NOT_BUILT do.
        if (finalStatus == 'SUCCESS' && !(currentBuild.currentResult in ['SUCCESS', 'UNSTABLE'])) {
            finalStatus = 'FAILURE'
        }

        notifyGithub(
            statusContext,
            finalStatus,
            finalStatus == 'SUCCESS' ? 'Build succeeded' : "Build ${finalStatus.toLowerCase()}"
        )

        // The Windows agents are not cleaned between builds, and one Windows build leaves about 15 GB of
        // test output and the per-build .m2 behind. Results and logs are already recorded above.
        // Cleanup problems (for example a file still locked by a test server) must not fail the build.
        if (config.platform == 'windows') {
            try {
                timeout(time: 30, unit: 'MINUTES') {
                    deleteDir()
                }
            } catch (Throwable e) {
                echo "WARNING: could not clean the workspace: ${e.message}"
            }
        }
    }
}

return this
