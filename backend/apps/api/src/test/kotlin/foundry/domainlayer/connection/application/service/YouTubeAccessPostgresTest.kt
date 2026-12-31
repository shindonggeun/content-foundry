package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.connection.application.port.out.NewYouTubeConnection
import foundry.domainlayer.connection.application.port.out.TokenCipher
import foundry.domainlayer.connection.application.port.out.YouTubeConnectionStore
import foundry.domainlayer.connection.domain.model.YOUTUBE_SCOPES
import foundry.domainlayer.connection.domain.model.YouTubeChannel
import foundry.domainlayer.connection.domain.model.YouTubeConnectionStatus
import foundry.support.FakeGoogleServer
import foundry.support.GoogleAnswer
import foundry.support.PostgresApiTest
import foundry.support.PostgresSettings
import foundry.support.YouTubeSettings
import foundry.support.addUser
import foundry.support.concurrently
import foundry.support.randomMfaKey
import foundry.support.randomSlug
import foundry.support.reply
import foundry.support.startApi
import foundry.support.youtubeId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionOperations
import java.time.Instant
import java.util.UUID

/** P3-63 의 갱신. 결과가 늦게 와도 토큰과 연결을 잃지 않는지 실제 PostgreSQL 과 가짜 Google 로 본다. */
@PostgresApiTest
@ContextConfiguration(initializers = [PostgresSettings::class, YouTubeSettings::class])
@TestPropertySource(properties = ["logging.level.foundry=DEBUG"])
@ExtendWith(OutputCaptureExtension::class)
class YouTubeAccessPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val google: FakeGoogleServer,
    private val access: YouTubeAccess,
    private val store: YouTubeConnectionStore,
    private val cipher: TokenCipher,
    private val transactions: TransactionOperations,
    passwords: PasswordHasher,
) {
    private val user = jdbc.addUser(passwords).id
    private val channel = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')").params(it, randomSlug()).update()
    }

    @BeforeEach
    fun reset() = google.reset()

    @AfterEach
    fun `nothing leaks`(output: CapturedOutput) = google.assertSecretsHidden(jdbc, output.all)

    @Test
    fun `confirmed connection gets a new access token every time`() {
        val connection = connect()
        val before = row()
        val grants = List(2) { access.accessToken(channel, "trace") }
        assertNotEquals(grants[0].accessToken, grants[1].accessToken)
        grants.forEach {
            assertEquals(connection.connectionId to connection.youtubeChannel.id, it.connectionId to it.youtubeChannelId)
            assertTrue(it.accessToken in google.secrets)
            assertFalse(it.accessToken in "$it")
            assertTrue(it.expiresAt in Instant.now().plusSeconds(3500)..Instant.now().plusSeconds(3600))
        }
        // access token 은 어디에도 저장하지 않는다
        assertEquals(before, row())
    }

    @Test
    fun `only a confirmed connection is used`() {
        assertRefused(YouTubeRefusal.NOT_CONNECTED)
        val pending = authorize()
        assertRefused(YouTubeRefusal.NOT_CONFIRMED)
        store.disconnect(pending.connectionId)
        assertRefused(YouTubeRefusal.NOT_CONNECTED)
        val ended = connect()
        store.requireReconnect(ended.connectionId, ended.refreshToken)
        assertRefused(YouTubeRefusal.RECONNECT_REQUIRED)
        assertEquals(0, google.requests.get())
        assertThrows(IllegalStateException::class.java) { transactions.execute { access.accessToken(channel, "trace") } }
    }

    @Test
    fun `ended grant needs a new connection`() {
        val connection = connect(token = "refresh-canary-ended".also(google.secrets::add))
        assertRefused(YouTubeRefusal.RECONNECT_REQUIRED)
        assertRefused(YouTubeRefusal.RECONNECT_REQUIRED)
        assertEquals(1, google.tokenRequests.size, "끝난 토큰을 다시 보내지 않는다")
        assertEquals(YouTubeConnectionStatus.RECONNECT_REQUIRED, store.find(channel)!!.status)
        assertEquals(null, store.findRefreshToken(connection.connectionId))
        val audit = jdbc.sql("SELECT actor_id::text, entity_id::text FROM audit_log WHERE channel_id = ? AND action = 'YOUTUBE_RECONNECT_REQUIRED'")
            .param(channel).query { rs, _ -> rs.getString(1) to rs.getString(2) }.list()
        assertEquals(listOf(null to "${connection.connectionId}"), audit)

        connect()
        access.accessToken(channel, "trace")
    }

    @Test
    fun `failure that says nothing about the grant keeps the connection`() {
        connect()
        val before = row()
        fun answer(status: Int, body: String): GoogleAnswer = { exchange, _ -> exchange.reply(status, body) }
        val lost: GoogleAnswer = { _, _ -> }
        val temporary = listOf(
            lost, answer(503, ""), answer(502, FakeGoogleServer.INVALID_GRANT), answer(429, """{"error":"rate_limit_exceeded"}"""),
            answer(200, "canary"), answer(200, """{"expires_in":3599}"""), answer(200, """{"access_token":"canary"}"""),
        )
        val unavailable = listOf(answer(401, """{"error":"invalid_client","error_description":"canary"}"""), answer(400, "canary"))
        for (reply in temporary) { google.onRefresh = reply; assertRefused(YouTubeRefusal.TEMPORARY) }
        for (reply in unavailable) { google.onRefresh = reply; assertRefused(YouTubeRefusal.UNAVAILABLE) }
        assertEquals(before, row())
        assertEquals(temporary.size + unavailable.size, google.tokenRequests.size, "부를 때마다 한 번만 보낸다")
    }

    @Test
    fun `concurrent refreshes keep one usable token`() {
        connect()
        val before = row()
        concurrently(8) { access.accessToken(channel, "trace") }
        assertEquals(before, row())

        google.rotates = true
        concurrently(8) { access.accessToken(channel, "trace") }
        assertNotEquals(before, row())
        google.rotates = false
        // 남은 토큰은 Google 이 실제로 준 것이라 다시 갱신된다
        access.accessToken(channel, "trace")
        assertEquals(17, google.tokenRequests.size)
        assertEquals(YouTubeConnectionStatus.CONNECTED, store.find(channel)!!.status)
    }

    @Test
    fun `late result does not touch what changed meanwhile`() {
        val first = connect()
        val ended: GoogleAnswer = { exchange, _ -> exchange.reply(400, FakeGoogleServer.INVALID_GRANT) }

        // 다른 호출이 먼저 새 토큰을 저장했다
        val newer = cipher.seal(google.issueRefreshToken(), refreshTokenContext(channel, first.connectionId))
        google.onRefresh = { exchange, reply ->
            store.replaceRefreshToken(first.connectionId, first.refreshToken, newer)
            ended(exchange, reply)
        }
        assertRefused(YouTubeRefusal.TEMPORARY)
        google.onRefresh = { _, reply -> reply() }
        access.accessToken(channel, "trace")

        // 해제하고 다시 연결했다
        lateinit var second: NewYouTubeConnection
        google.onRefresh = { exchange, reply -> store.disconnect(first.connectionId); second = connect(); ended(exchange, reply) }
        assertRefused(YouTubeRefusal.TEMPORARY)
        assertEquals(second.connectionId, store.find(channel)!!.connectionId)
        google.onRefresh = { _, reply -> reply() }
        assertEquals(second.connectionId, access.accessToken(channel, "trace").connectionId)

        // 갱신이 성공했지만 그 사이 해제했다. 새로 받은 토큰도 남기지 않는다
        google.rotates = true
        google.onRefresh = { _, reply -> store.disconnect(second.connectionId); reply() }
        assertRefused(YouTubeRefusal.NOT_CONNECTED)
        assertEquals(null, store.findRefreshToken(second.connectionId))

        // 다른 채널로 다시 연결했다
        val third = connect()
        google.onRefresh = { _, reply -> store.disconnect(third.connectionId); connect(); reply() }
        assertRefused(YouTubeRefusal.NOT_CONNECTED)
    }

    @Test
    fun `token sealed with the previous key moves to the current key`() {
        val token = google.issueRefreshToken()
        val connection = connect(token)
        val key = randomMfaKey().also(google.secrets::add)
        val settings = YouTubeSettings.ON + listOf("YOUTUBE_TOKEN_ENCRYPTION_KEY=$key", "YOUTUBE_TOKEN_PREVIOUS_KEYS=${YouTubeSettings.TOKEN_KEY}")
        startApi(*settings.toTypedArray()) { api ->
            val moved = api.getBean(YouTubeAccess::class.java)
            val otherGoogle = api.getBean(FakeGoogleServer::class.java)
            otherGoogle.issueRefreshToken(token)
            moved.accessToken(channel, "trace")
            val stored = store.findRefreshToken(connection.connectionId)!!
            assertNotEquals(connection.refreshToken.keyId, stored.keyId)
            moved.accessToken(channel, "trace")
            assertArrayEquals(stored.bytes, store.findRefreshToken(connection.connectionId)!!.bytes, "이미 옮겼으면 다시 쓰지 않는다")
            google.secrets += otherGoogle.secrets
        }
        // 앞의 키만 아는 서버는 요청하지 않고 연결도 그대로 둔다
        assertRefused(YouTubeRefusal.UNAVAILABLE)
        assertEquals(0, google.requests.get())
        assertEquals(YouTubeConnectionStatus.CONNECTED, store.find(channel)!!.status)
    }

    private fun authorize(token: String = google.issueRefreshToken()): NewYouTubeConnection {
        val id = UUID.randomUUID()
        return NewYouTubeConnection(
            id, channel, user, YouTubeChannel(youtubeId(), "채널"), YOUTUBE_SCOPES, cipher.seal(token, refreshTokenContext(channel, id)),
        ).also { assertTrue(store.saveAuthorized(it)) }
    }

    private fun connect(token: String = google.issueRefreshToken()): NewYouTubeConnection =
        authorize(token).also { assertTrue(store.confirm(channel, it.connectionId, it.youtubeChannel.id, user)) }

    private fun assertRefused(expected: YouTubeRefusal) {
        val refused = assertThrows(YouTubeAccessRefusedException::class.java) { access.accessToken(channel, "trace") }
        assertEquals(expected, refused.refusal)
    }

    private fun row(): String = jdbc.sql("SELECT to_jsonb(c)::text FROM channel_connections c WHERE channel_id = ?").param(channel)
        .query { rs, _ -> rs.getString(1) }.single()
}
