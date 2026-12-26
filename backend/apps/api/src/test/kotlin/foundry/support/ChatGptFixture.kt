package foundry.support

import foundry.adapter.chatgpt.CredentialFile
import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import foundry.application.auth.Actor
import foundry.application.connection.Credentials
import foundry.application.connection.StoredTokens
import foundry.application.connection.TokenFile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class RecordedAudit : AuditStore {
    val events = CopyOnWriteArrayList<AuditEvent>()

    /** 이 행동을 적을 때 실패한다. */
    @Volatile
    var failing: String? = null

    override fun record(event: AuditEvent) {
        check(event.action != failing) { "테스트 장애" }
        events += event
    }

    val actions get() = events.map { it.action }
}

class MovableClock(@Volatile var now: Instant = Instant.parse("2026-12-26T00:00:00Z")) : Clock() {
    override fun instant() = now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId) = this
    fun advance(duration: Duration) {
        now += duration
    }
}

/** 토큰을 담은 파일을 [connectionId] 의 연결로 만든다. */
fun TokenFile.store(connectionId: UUID, server: FakeAuthServer, expiresAt: Instant, refreshStartedAt: Instant? = null) {
    val tokens = StoredTokens(connectionId, server.issueTokens(expiresAt), refreshStartedAt)
    locked(Duration.ofSeconds(5)) { write(Credentials("urn:uuid:host-canary", FakeAuthServer.CLIENT_ID, tokens)) }
}

/** 가짜 인증 서버와 임시 폴더로 연결을 시험한다. 테스트마다 로그와 출력에 비밀값이 없는지 확인한다. */
@ExtendWith(OutputCaptureExtension::class)
abstract class ChatGptFixture {
    @TempDir
    lateinit var home: Path

    protected val server = FakeAuthServer()
    protected val store = FakeConnectionStore()
    protected val audit = RecordedAudit()
    protected val clock = MovableClock()
    protected val owner = Actor(UUID.randomUUID(), "owner", admin = true)
    protected val dir: Path by lazy { home.resolve("content-foundry/chatgpt") }
    protected val file by lazy { CredentialFile { dir } }
    protected val tokens get() = file.read()?.tokens

    @AfterEach
    fun `nothing secret is printed`(output: CapturedOutput) {
        server.close()
        assertFalse("canary" in output.all, output.all)
    }

    /** 연결을 만들고 ID 를 돌려준다. */
    protected fun connect(expiresIn: Duration = Duration.ofHours(1), refreshStartedAt: Instant? = null): UUID {
        val connectionId = UUID.randomUUID()
        file.store(connectionId, server, clock.now.plus(expiresIn), refreshStartedAt)
        store.connect(connectionId, owner.userId)
        return connectionId
    }

    protected fun assertNoSecret(failure: Throwable) = assertFalse("canary" in failure.stackTraceToString(), failure.stackTraceToString())
}
