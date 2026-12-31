package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.global.role.StreamShutdown
import foundry.support.Contracts
import foundry.support.EventReader
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.openProgress
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID

/**
 * 콘텐츠의 진행 스트림. P1-15 의 채널 경계와 P1-16.
 * 간격과 heartbeat, DB 장애는 시계를 돌리는 ProgressStreamerTest 에 있다. 오지 않는 사건은 시간 제한이 실패로 끝낸다.
 */
@PostgresApiTest
@Timeout(60)
class ContentEventsPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val shutdown: StreamShutdown,
    private val beans: ApplicationContext,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var script: ReviewedScript

    /** 열린 스트림이 권한을 잃는 길과, 다시 연결했을 때의 답. */
    enum class Loss(val status: Int, val code: String) {
        MEMBERSHIP(404, "RESOURCE_NOT_FOUND"),
        LOGOUT(401, "AUTHENTICATION_REQUIRED"),
        DISABLED(401, "AUTHENTICATION_REQUIRED"),
        MFA_PENDING(401, "MFA_REQUIRED"),
    }

    @BeforeEach
    fun createScript() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel)
    }

    /** 작업은 콘텐츠의 버전을 올리지 않지만 새 사건이 된다. 지난 revision 의 작업은 세지 않지만 바뀌면 알린다. */
    @Test
    fun `every change arrives as the whole progress and the version never goes back`() {
        val expiresAt = sessionExpiry()
        openProgress(port, session, script.content).use { stream ->
            assertEquals(200, stream.status)
            assertEquals("text/event-stream;charset=UTF-8", stream.header("Content-Type"))
            assertEquals("private, no-store, no-transform", stream.header("Cache-Control"))
            stream.assertNext(version = 1, "DRAFT", revisionNo = null)
            assertEquals(3000, stream.retry)

            val first = script.edit()
            stream.assertNext(version = 2, "DRAFT", revisionNo = 1)
            val approval = script.decide(first)
            stream.assertNext(version = 3, "ASSETS_PENDING", revisionNo = 1)

            val job = script.start(first, approval)
            stream.assertNext(version = 3, "ASSETS_PENDING", revisionNo = 1, "READY" to 1)
            script.start(first, approval)
            stream.assertNext(version = 3, "ASSETS_PENDING", revisionNo = 1, "READY" to 2)
            change(job.id, "status = 'BLOCKED'")
            stream.assertNext(version = 3, "ASSETS_PENDING", revisionNo = 1, "BLOCKED" to 1, "READY" to 1)
            val before = stream.lastEventId
            // 그 사이 다시 배정되면 상태가 같아도 바뀐 것이다
            change(job.id, "dispatch_generation = 2")
            stream.assertNext(version = 3, "ASSETS_PENDING", revisionNo = 1, "BLOCKED" to 1, "READY" to 1)
            assertNotEquals(before, stream.lastEventId)

            script.edit()
            stream.assertNext(version = 4, "SCRIPT_READY", revisionNo = 2)
            change(job.id, "status = 'CANCELLED'")
            stream.assertNext(version = 4, "SCRIPT_READY", revisionNo = 2)
        }
        assertEquals(expiresAt, sessionExpiry(), "스트림이 세션의 만료를 늘리지 않는다")
    }

    /** P1-16. 끊긴 사이의 변경은 하나로 합쳐 받고, 바뀐 것이 없으면 바뀔 때까지 기다린다. */
    @Test
    fun `reconnecting continues from the current progress`() {
        val last = openProgress(port, session, script.content).use { stream ->
            stream.assertNext(version = 1, "DRAFT", revisionNo = null)
            checkNotNull(stream.lastEventId)
        }
        openProgress(port, session, script.content, last).use { stream ->
            // 첫 줄이 왔으면 지금 상태를 읽은 뒤다. 보낼 것이었으면 이 변경보다 먼저 온다
            script.edit()
            stream.assertNext(version = 2, "DRAFT", revisionNo = 1)
            assertEquals(3000, stream.retry)
        }
        script.edit()
        script.edit()
        openProgress(port, session, script.content, last).use { it.assertNext(version = 4, "DRAFT", revisionNo = 3) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["1", "9-0000000000000000", "1-zzzzzzzzzzzzzzzz", "{\"a\":1}", "' OR 1=1"])
    fun `an id the server never sent gets the current progress`(lastEventId: String) {
        openProgress(port, session, script.content, lastEventId)
            .use { it.assertNext(version = 1, "DRAFT", revisionNo = null) }
        openProgress(port, session, script.content, "1".repeat(4000))
            .use { it.assertNext(version = 1, "DRAFT", revisionNo = null) }
    }

    /** P1-15. 스트림이 열리기 전에 보통의 오류로 답한다. */
    @Test
    fun `a content of another channel looks like a missing one`() {
        val stranger = jdbc.addUser(passwords).openSession(port)
        val (foreign, missing) = listOf(script.content, UUID.randomUUID()).map { reconnect(stranger, it) }
        assertError(404, "RESOURCE_NOT_FOUND", foreign)
        assertEquals(errorWithoutTraceId(missing), errorWithoutTraceId(foreign))
        assertEquals(missing.headers().map().keys, foreign.headers().map().keys)
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/contents/${script.content}/events"))
    }

    /** P1-15. 권한을 잃은 뒤의 변경은 보내지 않고 닫는다. */
    @ParameterizedTest
    @EnumSource(Loss::class)
    fun `a stream ends when its permission does`(loss: Loss) {
        val viewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }
        val session = viewer.openSession(port)
        openProgress(port, session, script.content).use { stream ->
            stream.assertNext(version = 1, "DRAFT", revisionNo = null)
            when (loss) {
                Loss.MEMBERSHIP -> jdbc.sql("DELETE FROM channel_members WHERE user_id = ?").param(viewer.id).update()
                Loss.LOGOUT -> request(port, "POST", "/api/v1/auth/logout", *session.headers).also { assertEquals(204, it.statusCode()) }
                Loss.DISABLED -> jdbc.sql("UPDATE users SET enabled = false WHERE id = ?").param(viewer.id).update()
                // 다른 기기에서 2단계 인증을 켠 것과 같다
                Loss.MFA_PENDING -> jdbc.sql(
                    "INSERT INTO user_mfa (user_id, key_id, secret_ciphertext, enabled_at) " +
                        "VALUES (?, repeat('0', 16), decode(repeat('00', 48), 'hex'), now())",
                ).param(viewer.id).update()
            }
            script.edit()
            assertEquals(emptyList<Any>(), stream.rest())
        }
        assertError(loss.status, loss.code, reconnect(session, script.content))
    }

    /** 스트림은 DB 연결을 잡고 있지 않아, 연결 풀(4)보다 훨씬 많이 열어도 다른 요청이 답을 받는다. */
    @Test
    fun `many streams leave the api working and end together when the server stops`() {
        val streams = mutableListOf<EventReader>()
        try {
            repeat(50) { streams += openInPlace() }
            concurrently(8) { request(port, "GET", "/api/v1/contents/${script.content}", *session.headers).json("Content") }

            // 넘친 것도 지금 상태는 받고, 같은 id 를 갖고 있어도 받는다. 권한이 없으면 자리가 없어도 404 다
            openProgress(port, session, script.content, streams.first().lastEventId).use { full ->
                full.assertNext(version = 1, "DRAFT", revisionNo = null)
                assertEquals(10_000, full.retry)
                assertEquals(emptyList<Any>(), full.rest())
            }
            assertError(404, "RESOURCE_NOT_FOUND", reconnect(session, UUID.randomUUID()))

            script.edit()
            streams.forEach { it.assertNext(version = 2, "DRAFT", revisionNo = 1) }
            shutdown.stop()
            streams.forEach { assertEquals(emptyList<Any>(), it.rest()) }
        } finally {
            shutdown.start()
            streams.forEach { it.close() }
        }
        openProgress(port, session, script.content).use {
            it.assertNext(version = 2, "DRAFT", revisionNo = 1)
            assertEquals(3000, it.retry, "자리를 돌려받았다")
        }
    }

    /** 본문이 없는 응답은 끊겨도 알 수 없다. 자리를 잡으면 10분 동안 돌려주지 않아 아래의 스트림이 열리지 않는다. */
    @Test
    fun `a head request does not take a place`() {
        val head = { content: UUID -> request(port, "HEAD", "/api/v1/contents/$content/events", *session.headers) }
        repeat(50) {
            val response = head(script.content)
            assertEquals(200, response.statusCode())
            assertEquals("text/event-stream;charset=UTF-8", response.headers().firstValue("Content-Type").get())
        }
        assertEquals(404, head(UUID.randomUUID()).statusCode())
        openInPlace().close()
    }

    /** 앞 테스트가 끊은 스트림은 서버가 다음에 쓸 때(길면 10초)까지 자리를 갖고 있어, 자리가 날 때까지 다시 연다. */
    private fun openInPlace(): EventReader {
        while (true) {
            val stream = openProgress(port, session, script.content)
            stream.assertNext(version = 1, "DRAFT", revisionNo = null)
            if (stream.retry == 3000) return stream
            stream.close()
            Thread.sleep(200)
        }
    }

    private fun EventReader.assertNext(version: Int, state: String, revisionNo: Int?, vararg jobs: Pair<String, Int>) {
        val (name, data) = checkNotNull(next()) { "스트림이 끝났다" }
        assertEquals("snapshot", name)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ContentSnapshotEvent"), data))
        assertTrue(lastEventId.orEmpty().matches(Regex("$version-[0-9a-f]{16}")), "$lastEventId")
        val expected = mapOf(
            "contentId" to "${script.content}", "version" to version, "state" to state, "revisionNo" to revisionNo,
            "jobs" to jobs.toMap(),
        )
        assertEquals(Contracts.json.valueToTree<JsonNode>(expected), data)
    }

    /** 스트림이 열리지 않아야 하는 요청. */
    private fun reconnect(session: TestSession, content: UUID) =
        request(port, "GET", "/api/v1/contents/$content/events", *session.headers, "Accept", "text/event-stream")

    private fun change(job: UUID, set: String) {
        assertEquals(1, jdbc.sql("UPDATE jobs SET $set WHERE id = ?").param(job).update())
    }

    private fun sessionExpiry(): OffsetDateTime =
        jdbc.sql("SELECT expires_at FROM user_sessions WHERE user_id = ?").param(owner.id).query(OffsetDateTime::class.java).single()
}
