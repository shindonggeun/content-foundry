package foundry

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.application.service.ChatGptAccess
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.support.FakeAuthServer
import foundry.support.KafkaEnv
import foundry.support.RecordingHandler
import foundry.support.TestSession
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.assertError
import foundry.support.createTopic
import foundry.support.eventually
import foundry.support.newChannel
import foundry.support.scrape
import foundry.support.startRole
import foundry.support.startRun
import foundry.support.startWorkflowApi
import foundry.support.store
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val DEBUG = "logging.level.foundry=DEBUG"

/** P5-04. 비밀값과 원문이 지나는 자리에 표시한 글자를 심고, 모두 실패시킨 뒤 로그와 지표에 없는지 본다. */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class SecretLogTest @Autowired constructor(private val workflow: Workflow) {
    private val env = KafkaEnv("job.discovery.v1", "workflow.events.v1")
    private val admin = workflow.jdbc.addUser(BcryptPasswordHasher(), admin = true)
    private val scraped = mutableListOf<String>()

    @BeforeEach
    fun reset() = workflow.reset()

    @AfterEach
    fun disconnect() {
        workflow.jdbc.sql("DELETE FROM provider_connections").update()
    }

    /** FakeAuthServer 의 토큰에도 canary 가 들어 있다. */
    @Test
    fun `secrets and prompts never reach the logs or the metrics`(output: CapturedOutput) {
        lateinit var session: TestSession
        val job = startWorkflowApi(DEBUG) { api ->
            session = admin.openSession(api.apiPort)
            val channel = newChannel(api.apiPort, session)
            failToSave(api.apiPort, session, channel)
            session.startRun(api.apiPort, channel).also { scraped += api.scrape() }
        }
        workflow.jdbc.sql("""UPDATE jobs SET input = '{"prompt":"input-canary"}' WHERE id = ?""").param(job).update()

        // 명령이 이미 토픽에 있어 기동이 끝나기 전에 handler 가 불릴 수 있다
        val worker = CompletableFuture<ConfigurableApplicationContext>()
        lateinit var token: String
        val handler = RecordingHandler { accepted, _ -> worker.get(30, TimeUnit.SECONDS).failWithEverySecret(accepted) { token = it } }
        startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms", "--$DEBUG", "--METRICS_PORT=0").use { orchestrator ->
            eventually { workflow.jdbc.sql("SELECT status FROM outbox_events").query(String::class.java).single() == "SENT" }
            startRole(env, "worker", "--$DEBUG", "--METRICS_PORT=0", handler = handler).use {
                worker.complete(it)
                eventually { "작업의 결과를 적었습니다" in output.all }
                scraped += listOf(it.scrape(), orchestrator.scrape())
            }
        }

        // 심은 자리를 실제로 지나 실패했다
        assertEquals("input-canary", handler.received.single().input["prompt"])
        assertTrue("canary" in token)
        val failure = output.all.lines().single { "작업이 예외로 끝났습니다" in it }
        assertTrue("cause=SignedUrlException <- IllegalArgumentException" in failure, failure)
        assertTrue("violates check constraint \"no_canary\"" in output.all, "제약 위반이 로그에 있어야 한다")

        val secrets = listOf("canary", "X-Amz-Signature", session.cookie.substringAfter('='), session.csrfToken, admin.password)
        (scraped + output.all.replace("no_canary", "")).forEach { text -> secrets.forEach { assertFalse(it in text, lineWith(it, text)) } }
    }

    /** PostgreSQL 은 거절한 행의 내용을 오류의 Detail 에 적고, API 는 모르는 예외의 메시지를 로그에 남긴다. */
    private fun failToSave(port: Int, session: TestSession, channel: UUID) {
        workflow.jdbc.sql("ALTER TABLE topics ADD CONSTRAINT no_canary CHECK (title NOT LIKE '%canary%') NOT VALID").update()
        try {
            assertError(500, "INTERNAL_ERROR", createTopic(port, session, channel, title = "title-canary", brief = "script-canary"))
        } finally {
            workflow.jdbc.sql("ALTER TABLE topics DROP CONSTRAINT no_canary").update()
        }
    }

    private class SignedUrlException(message: String, cause: Throwable) : RuntimeException(message, cause)

    /** 토큰, 프롬프트, 서명 주소를 실제 경로로 쓴 뒤 그 값을 모두 적은 예외를 던진다. */
    private fun ConfigurableApplicationContext.failWithEverySecret(job: AcceptedJob, received: (String) -> Unit) {
        val connectionId = UUID.randomUUID()
        getBean(ConnectionStore::class.java).connect(connectionId, admin.id)
        getBean(CredentialFile::class.java).store(connectionId, getBean(FakeAuthServer::class.java), expiresAt = Instant.now().minusSeconds(1))
        val token = getBean(ChatGptAccess::class.java).accessToken(admin.id, UsePurpose.USER_REQUEST).also(received)
        val provider = getBean(ProviderPort::class.java)
        val prepared = provider.prepare(ProviderRequest("request-${job.id}", ImageInput("image-canary", 16, 9), Instant.now()))
        provider.submit(prepared)
        throw SignedUrlException("PUT http://127.0.0.1/x?X-Amz-Signature=canary $prepared $token", IllegalArgumentException("${job.input}"))
    }

    private fun lineWith(secret: String, text: String) = "$secret: " + text.lines().firstOrNull { secret in it }
}
