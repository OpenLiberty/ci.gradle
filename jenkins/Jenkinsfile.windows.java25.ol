pipeline {

    agent { label 'common-components-windows' }

    options {
        disableConcurrentBuilds(abortPrevious: true)
    }

    stages {

        stage('Build') {

            steps {

                script {

                    load('jenkins/buildPipeline.groovy').run(
                        platform: 'windows',
                        javaVersion: '25',
                        runtime: 'ol'
                    )
                }
            }
        }
    }
}
