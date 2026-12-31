// 격리 리허설 전용 Jenkins 초기화. rehearse.sh가 JENKINS_HOME/init.groovy.d에 넣는다. 공유 Jenkins에서 쓰지 않는다.
import com.cloudbees.plugins.credentials.CredentialsScope
import com.cloudbees.plugins.credentials.SystemCredentialsProvider
import hudson.slaves.EnvironmentVariablesNodeProperty
import hudson.util.Secret
import jenkins.branch.BranchSource
import jenkins.model.Jenkins
import jenkins.plugins.git.GitSCMSource
import jenkins.plugins.git.traits.BranchDiscoveryTrait
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject

def jenkins = Jenkins.get()
jenkins.crumbIssuer = null
jenkins.numExecutors = 6
jenkins.labelString = 'builder deploy-backend-prod deploy-frontend-prod'
jenkins.quietPeriod = 0
def vars = new EnvironmentVariablesNodeProperty()
['CF_AUTO_DEPLOY', 'VAULT_ADDR', 'CI_INTERVAL', 'CI_MAX_POLLS'].each { vars.envVars.put(it, System.getenv(it)) }
jenkins.globalNodeProperties.add(vars)
def store = SystemCredentialsProvider.instance
['content-foundry-vault-role-id', 'content-foundry-vault-secret-id'].each {
    store.credentials.add(new StringCredentialsImpl(CredentialsScope.GLOBAL, it, '', Secret.fromString('rehearsal-only')))
}
store.save()
jenkins.save()
['api', 'web'].each { target ->
    def job = jenkins.createProject(WorkflowMultiBranchProject, 'content-foundry-' + target)
    job.projectFactory.scriptPath = 'Jenkinsfile-' + target
    def source = new GitSCMSource('https://github.com/shindonggeun/content-foundry.git')
    source.id = target
    source.traits = [new BranchDiscoveryTrait()]
    job.sourcesList.add(new BranchSource(source))
    job.save()
}
