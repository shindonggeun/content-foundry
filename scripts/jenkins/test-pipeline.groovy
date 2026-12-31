// 저장소 루트에서 groovy scripts/jenkins/test-pipeline.groovy
// 실제 진입점과 공통부를 읽되 Jenkins, 셸, 저장소, 자격 증명에는 접근하지 않는다.
import org.codehaus.groovy.runtime.InvokerHelper

def shell = new GroovyShell()
def scripts = [:]
['Jenkinsfile-api', 'Jenkinsfile-web', 'Jenkinsfile.deploy-common.groovy'].each { name ->
    scripts[name] = shell.parse(new File(name)).getClass()
}

def push = 'jenkins.branch.BranchEventCause'
def index = 'jenkins.branch.BranchIndexingCause'
def timer = 'hudson.triggers.TimerTrigger$TimerTriggerCause'
def human = 'hudson.model.Cause$UserIdCause'
def origin = 'https://github.com/shindonggeun/content-foundry.git'
def head = 'a' * 40
def previous = 'b' * 40

def rehearse = { String target, Map options = [:] ->
    def env = [BRANCH_NAME: 'main'] + (options.env ?: [:])
    def causes = (options.containsKey('causes') ? options.causes : [push]).collect { [_class: it] }
    def build = [getBuildCauses: { -> causes }]
    def scm = [userRemoteConfigs: [[url: options.remote ?: origin]]]
    def params = [DEPLOY_COMMIT: '', ROLLBACK_DRILL: false] + (options.params ?: [:])
    def calls = []
    def nodes = []
    def locks = 0
    def locked = false
    def agent = null
    def failure = null
    def binding = new Binding([env: env, currentBuild: build, scm: scm, params: params])
    def runFile = { String name ->
        assert scripts.containsKey(name)
        InvokerHelper.createScript(scripts[name], binding).run()
    }
    def dsl = binding.variables
    dsl.load = { name -> runFile(name) }
    dsl.checkout = { source -> assert source.is(scm); [GIT_COMMIT: head] }
    dsl.node = { label, Closure body ->
        assert agent == null
        agent = label
        nodes << label
        try { body() } finally { agent = null }
    }
    dsl.lock = { Map spec, Closure body ->
        assert spec.resource == 'content-foundry-prod-deploy'
        assert !locked && locks == 0
        locks++
        locked = true
        try { body() } finally { locked = false }
    }
    dsl.withEnv = { entries, Closure body ->
        def saved = env.clone()
        entries.each { entry ->
            def parts = entry.toString().split('=', 2)
            env[parts[0]] = parts[1]
        }
        try { body() } finally { env.clear(); env.putAll(saved) }
    }
    ['stage', 'timeout', 'withCredentials'].each { name ->
        dsl[name] = { spec, Closure body -> body() }
    }
    ['echo', 'properties', 'parameters', 'buildDiscarder', 'logRotator', 'string', 'booleanParam'].each { name ->
        dsl[name] = { value -> value }
    }
    dsl.disableConcurrentBuilds = { -> null }
    dsl.deleteDir = { -> null }
    dsl.error = { message -> throw new IllegalStateException(message.toString()) }
    dsl.sh = { command ->
        Map step = command instanceof Map ? command : [script: command]
        String text = step.script
        def match = text =~ /scripts\/jenkins\/([a-z-]+)\.sh/
        if (!match.find()) {
            // 소스 준비와 정리도 문자열로만 받는다.
            assert !step.returnStdout && !step.returnStatus : text
            return null
        }
        String tool = match.group(1)
        assert agent
        if (tool in ['resolve-commit', 'wait-ci']) {
            assert agent == 'builder' && !locked
        } else {
            assert locked : tool
        }
        if (tool == 'vault-env') return null
        assert tool in ['resolve-commit', 'wait-ci', 'plan', 'backup', 'deploy']
        calls << tool
        String sha = params.DEPLOY_COMMIT ? previous : head
        if (tool == 'resolve-commit') {
            assert step.returnStdout
            assert env.WANTED == params.DEPLOY_COMMIT
            return sha + '\n'
        }
        if (tool == 'backup') {
            assert agent == 'deploy-backend-prod'
            if (options.backupFailure) throw new IllegalStateException('가짜 백업 실패')
            return null
        }
        assert step.returnStatus
        if (tool == 'wait-ci') {
            assert env.CHECK_LATEST == (params.DEPLOY_COMMIT ? '0' : '1')
            assert env.CI_SHA == sha
            assert env.CI_WORKFLOWS == (target == 'api' ? 'backend-ci web-ci' : 'web-ci')
        }
        if (tool in ['plan', 'deploy']) {
            assert agent == (target == 'api' ? 'deploy-backend-prod' : 'deploy-frontend-prod')
            assert env.TARGET == target && env.REVISION == sha
            assert env.CHECK_LATEST == (params.DEPLOY_COMMIT ? '0' : '1')
            if (tool == 'plan') assert env.AUTO_DEPLOY == (causes.any { it._class == push } ? '1' : '0')
            if (tool == 'deploy') assert env.ROLLBACK_DRILL == (params.ROLLBACK_DRILL ? '1' : '0')
        }
        def key = tool == 'plan' ? 'plan' + calls.count('plan') : tool
        return options.statuses?.get(key) ?: 0
    }
    try {
        runFile('Jenkinsfile-' + target)
    } catch (IllegalStateException ex) {
        failure = ex.message
    }
    assert !locked && agent == null
    if (options.backupFailure) assert failure == '가짜 백업 실패'
    else if (options.expectError) assert failure
    else assert failure == null : failure
    [calls: calls, nodes: nodes, result: build.result, description: build.description]
}

def enabled = [CF_AUTO_DEPLOY: 'true']
def complete = ['resolve-commit', 'wait-ci', 'plan', 'backup', 'plan', 'deploy']
['api', 'web'].each { target ->
    def skipped = { Map options ->
        def result = rehearse(target, options)
        assert result.result == 'NOT_BUILT' && result.calls.empty : options
        assert result.nodes.every { it == 'builder' }
    }
    skipped([:])
    skipped(env: [CF_AUTO_DEPLOY: 'false'])
    skipped(env: [CF_AUTO_DEPLOY: 'TRUE'])
    skipped(env: enabled, params: [DEPLOY_COMMIT: previous])
    skipped(env: enabled, params: [ROLLBACK_DRILL: true])
    [[], [push, human], [human, human], [index], [index, index], [timer], [push, timer]].each { causes ->
        skipped(env: enabled, causes: causes)
    }
    [[BRANCH_NAME: 'feature'], [CHANGE_ID: '123'], [CHANGE_FORK: 'fork'], [TAG_NAME: 'v1']].each { extra ->
        def result = rehearse(target, [env: enabled + extra])
        assert result.result == 'NOT_BUILT' && result.nodes.empty && result.calls.empty
    }
    skipped(env: enabled, remote: 'https://github.com/another-owner/content-foundry.git')

    // 대기 중 들어온 push 여러 개와 인덱싱은 Jenkins가 한 빌드로 합친다.
    [[env: enabled], [env: enabled, causes: [push, push, push]], [env: enabled, causes: [index, push]], [causes: [human]], [causes: [human], params: [DEPLOY_COMMIT: previous]]].each { options ->
        def result = rehearse(target, options)
        assert result.calls == complete && result.result in [null, 'SUCCESS']
        def deployAgent = target == 'api' ? 'deploy-backend-prod' : 'deploy-frontend-prod'
        assert result.nodes[-3..-1] == [deployAgent, 'deploy-backend-prod', deployAgent]
    }
    // CI 대기 중, 잠금 획득 뒤, 백업 뒤, 실제 교체 직전 각각 더 새 커밋이 생겼다.
    ['wait-ci': 2, plan1: 3, plan2: 5, deploy: 6].each { step, count ->
        def result = rehearse(target, [env: enabled, statuses: [(step): 3]])
        assert result.result == 'NOT_BUILT' && result.calls == complete.take(count)
    }
    def failed = rehearse(target, [env: enabled, backupFailure: true])
    assert failed.calls == complete.take(4)
    ['wait-ci': 2, plan1: 3, plan2: 5, deploy: 6].each { step, count ->
        def result = rehearse(target, [env: enabled, statuses: [(step): 1], expectError: true])
        assert result.calls == complete.take(count)
    }
    def rollback = rehearse(target, [causes: [human], params: [ROLLBACK_DRILL: true],
                                      statuses: [deploy: 2], expectError: true])
    assert rollback.calls == complete
    assert rollback.description.contains('직전 이미지 복귀') && !rollback.description.contains('배포됨')
    println "통과: ${target} 진입 조건, 수동·자동 배포 순서, 최신성 검사와 실패 중단"
}
