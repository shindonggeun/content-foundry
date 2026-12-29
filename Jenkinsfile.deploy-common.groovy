// Jenkinsfile-api 와 Jenkinsfile-web 이 load 해서 run(config) 을 부른다.
//   1. CI 확인 (builder)       배포할 내용이 main 의 CI 를 통과했는지 본다
//   2. 운영 배포 (deploy agent) Vault → 임시 env 파일(600) → 이미지 빌드, 교체, 확인, 실패하면 되돌림
// 비밀값은 Groovy 변수에 담지 않는다. 여기에는 credential 이름만 있다(Jenkins 폴더 content-foundry 범위).
// VAULT_ADDR 는 Jenkins 전역 환경 변수다.

def run(Map config) {
    properties([
        buildDiscarder(logRotator(numToKeepStr: '30')),
        disableConcurrentBuilds(),
        parameters([
            string(name: 'DEPLOY_COMMIT', defaultValue: '', trim: true,
                   description: '비우면 main 의 끝. 되돌릴 때는 main 에 있는 이전 커밋의 SHA'),
            booleanParam(name: 'ROLLBACK_DRILL', defaultValue: false,
                         description: '배포 뒤 확인을 일부러 실패시켜 직전 이미지로 돌아가는지 시험한다'),
        ]),
    ])

    // 브랜치를 처음 찾았거나 main 이 바뀌어 저절로 시작된 빌드는 파라미터만 등록하고 끝낸다
    if (currentBuild.getBuildCauses('hudson.model.Cause$UserIdCause').isEmpty()) {
        echo '사람이 시작한 빌드가 아니라 배포하지 않는다. Build with Parameters 로 시작한다'
        currentBuild.result = 'NOT_BUILT'
        return
    }

    String sha = null
    stage('CI 확인') {
        node('builder') {
            try {
                checkout scm
                withEnv(["WANTED=${params.DEPLOY_COMMIT ?: ''}"]) {
                    sha = sh(returnStdout: true, script: 'bash scripts/jenkins/resolve-commit.sh').trim()
                }
                currentBuild.description = "${config.target} ${sha.substring(0, 12)}"
                timeout(time: 45, unit: 'MINUTES') {
                    withEnv(["CI_SHA=${sha}", "CI_WORKFLOWS=${config.ciWorkflows}"]) {
                        sh 'bash scripts/jenkins/wait-ci.sh'
                    }
                }
            } finally {
                deleteDir()
            }
        }
    }

    // 두 작업이 같은 서버와 네트워크를 쓰므로 차례로 배포한다
    lock(resource: 'content-foundry-prod-deploy') {
        node(config.deployAgentLabel) {
            try {
                stage('운영 배포') {
                    // 앞 빌드가 강제로 끊겼으면 비밀 폴더가 남아 있을 수 있다
                    sh 'rm -rf .deploy-secrets .deploy-src'
                    checkout scm
                    withEnv(["SHA=${sha}"]) {
                        sh 'mkdir .deploy-src && git archive "$SHA" | tar -x -C .deploy-src'
                        // 화면 폴더가 web 이던 커밋(#121 전)으로 되돌릴 때도 아래 스크립트가 찾는 자리에 둔다
                        sh '[ -d .deploy-src/frontend ] || cp -r .deploy-src/web .deploy-src/frontend'
                    }
                    withCredentials([string(credentialsId: 'content-foundry-vault-role-id', variable: 'VAULT_ROLE_ID'),
                                     string(credentialsId: 'content-foundry-vault-secret-id', variable: 'VAULT_SECRET_ID')]) {
                        withEnv(["VAULT_PATH=${config.vaultPath}", 'ENV_FILE=.deploy-secrets/env',
                                 "COMPOSE_FILE=.deploy-src/${config.composeFile}", "PIPELINE_KEYS=${config.imageVariable}"]) {
                            sh 'bash scripts/jenkins/vault-env.sh'
                        }
                    }
                    int rc
                    withEnv(["TARGET=${config.target}", "REVISION=${sha}", 'SOURCE=.deploy-src', 'ENV_FILE=.deploy-secrets/env',
                             "ROLLBACK_DRILL=${params.ROLLBACK_DRILL ? 1 : 0}"]) {
                        rc = sh(returnStatus: true, script: 'bash scripts/jenkins/deploy.sh')
                    }
                    if (rc == 2) {
                        currentBuild.description += ' 되돌림'
                        error '배포 확인에 실패해 직전 이미지로 되돌렸다'
                    }
                    if (rc != 0) {
                        currentBuild.description += ' 실패'
                        error '배포하지 못했다. 로그의 마지막 안내를 본다'
                    }
                    currentBuild.description += ' 배포됨'
                }
            } finally {
                sh 'rm -rf .deploy-secrets .deploy-src || true'
                deleteDir()
            }
        }
    }
}

return this
