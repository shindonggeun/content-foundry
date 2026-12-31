// 원본 main의 Jenkinsfile-api와 Jenkinsfile-web에서만 호출한다.
def run(Map config) {
    properties([
        buildDiscarder(logRotator(numToKeepStr: '30')),
        // 교체에 들어간 빌드는 기동 확인 및 복귀까지 마친다.
        disableConcurrentBuilds(),
        parameters([
            string(name: 'DEPLOY_COMMIT', defaultValue: '', trim: true,
                   description: '비우면 원격 main의 끝. 수동 복귀는 main에 있는 이전 SHA'),
            booleanParam(name: 'ROLLBACK_DRILL', defaultValue: false,
                         description: '수동 배포 뒤 확인을 실패시켜 직전 이미지로 돌아가는지 시험한다'),
        ]),
    ])

    // 대기 중 들어온 push는 한 빌드로 합쳐지고 원인이 여러 개 남는다. 인덱싱이 함께 합쳐져도 push가 있으면 받는다.
    def causes = currentBuild.getBuildCauses().collect { it._class }
    String push = 'jenkins.branch.BranchEventCause'
    boolean manual = causes == ['hudson.model.Cause$UserIdCause']
    boolean pushed = push in causes && causes.every { it in [push, 'jenkins.branch.BranchIndexingCause'] }
    String wanted = params.DEPLOY_COMMIT ?: ''
    if (!manual && (!pushed || env.CF_AUTO_DEPLOY != 'true' || wanted || params.ROLLBACK_DRILL)) {
        echo '자동 배포 비활성 또는 허용하지 않은 시작 조건'
        currentBuild.result = 'NOT_BUILT'
        return
    }

    String sha
    int rc
    withEnv(["TARGET=${config.target}", "AUTO_DEPLOY=${manual ? 0 : 1}", "CHECK_LATEST=${wanted ? 0 : 1}"]) {
        stage('CI 확인') {
            node('builder') {
                try {
                    checkout scm
                    withEnv(["WANTED=${wanted}"]) {
                        sha = sh(returnStdout: true, script: 'bash scripts/jenkins/resolve-commit.sh').trim()
                    }
                    currentBuild.description = "${config.target} ${manual ? '수동' : '자동'} ${sha}"
                    timeout(time: 45, unit: 'MINUTES') {
                        withEnv(["CI_SHA=${sha}", "CI_WORKFLOWS=${config.ciWorkflows}"]) {
                            rc = sh(returnStatus: true, script: 'bash scripts/jenkins/wait-ci.sh')
                        }
                    }
                } finally {
                    deleteDir()
                }
            }
        }
        if (!proceed(rc, 'CI 확인')) return

        withEnv(["REVISION=${sha}", "CI_WORKFLOWS=${config.ciWorkflows}", 'ENV_FILE=.deploy-secrets/env', 'SOURCE=.deploy-src',
                 "ROLLBACK_DRILL=${manual && params.ROLLBACK_DRILL ? 1 : 0}"]) {
            lock(resource: 'content-foundry-prod-deploy') {
                stage('누적 변경 확인') {
                    workspace(config.deployAgentLabel) { rc = plan() }
                }
                if (!proceed(rc, '잠금 뒤 판정')) return
                // 같은 잠금을 쓰는 예약 잡을 중첩 호출하지 않는다.
                stage('배포 전 백업') {
                    workspace('deploy-backend-prod') {
                        secrets('kv/content-foundry/backend/prod/env', 'scripts/jenkins/backup.keys', '')
                        timeout(time: 30, unit: 'MINUTES') {
                            sh 'bash scripts/jenkins/backup.sh'
                        }
                    }
                }
                stage('운영 배포') {
                    workspace(config.deployAgentLabel) {
                        if (!proceed(plan(), '백업 뒤 판정')) return
                        sh 'mkdir .deploy-src && git archive "$REVISION" | tar -x -C .deploy-src'
                        sh '[ -d .deploy-src/frontend ] || cp -r .deploy-src/web .deploy-src/frontend'
                        secrets(config.vaultPath, ".deploy-src/${config.composeFile}", config.imageVariable)
                        rc = sh(returnStatus: true, script: 'bash scripts/jenkins/deploy.sh')
                        if (rc == 2) {
                            currentBuild.description += ' 직전 이미지 복귀'
                            error '기동 확인 실패로 직전 이미지로 복귀했다'
                        }
                        if (proceed(rc, '교체')) currentBuild.description += ' 배포됨'
                    }
                }
            }
        }
    }
}

def workspace(String label, Closure action) {
    node(label) {
        try {
            deleteDir()
            checkout scm
            action()
        } finally {
            deleteDir()
        }
    }
}

def plan() {
    // 멀티브랜치의 checkout은 오래된 이벤트 커밋에 고정될 수 있다.
    sh 'git fetch --quiet --no-tags origin refs/heads/main && git merge-base --is-ancestor "$REVISION" FETCH_HEAD'
    return sh(returnStatus: true, script: 'bash scripts/jenkins/plan.sh')
}

def proceed(int rc, String step) {
    if (rc == 0) return true
    if (rc == 3) {
        currentBuild.description += " ${step} 생략"
        currentBuild.result = 'NOT_BUILT'
        return false
    }
    currentBuild.description += " ${step} 실패"
    error "${step} 실패. 로그의 마지막 안내를 확인한다"
}

def secrets(String path, String compose, String keys) {
    withCredentials([string(credentialsId: 'content-foundry-vault-role-id', variable: 'VAULT_ROLE_ID'),
                     string(credentialsId: 'content-foundry-vault-secret-id', variable: 'VAULT_SECRET_ID')]) {
        withEnv(["VAULT_PATH=${path}", "COMPOSE_FILE=${compose}", "PIPELINE_KEYS=${keys}"]) {
            sh 'bash scripts/jenkins/vault-env.sh'
        }
    }
}

return this
