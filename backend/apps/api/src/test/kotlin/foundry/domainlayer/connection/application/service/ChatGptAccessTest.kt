package foundry.domainlayer.connection.application.service

import com.sun.net.httpserver.HttpExchange
import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.support.ChatGptFixture
import foundry.support.FakeAuthServer
import foundry.support.reply
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

/** access token 을 내주는 조건과 갱신. 프로세스 사이의 잠금은 [ChatGptRefreshProcessTest] 가 본다. */
class ChatGptAccessTest : ChatGptFixture() {
    @Test
    fun `token that lasts is returned without a request`() {
        connect(expiresIn = Duration.ofMinutes(5))
        assertEquals("access-canary-1", access())
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `legacy access is ignored and removed before sending the first refresh`() {
        val id = connect()
        val path = dir.resolve("credentials.json")
        val old = """
            {"hostId":"urn:uuid:host-canary","clientId":"${FakeAuthServer.CLIENT_ID}",
             "tokens":{"connectionId":"$id","access":"legacy-access-canary","refresh":"refresh-canary-1",
             "issuedAt":"${clock.now}","expiresAt":"${clock.now.plusSeconds(3600)}"}}
        """.trimIndent()
        Files.writeString(path, old)
        assertNull(tokens!!.issued.access)
        val marked = CountDownLatch(1)
        server.onRefresh = {
            if ("access" !in Files.readString(path) && tokens!!.refreshStartedAt != null) marked.countDown()
            with(server) { it.replyTokens() }
        }
        assertTrue(access() == "access-canary-2")
        assertEquals(0L, marked.count)
        assertFalse("access" in Files.readString(path))
        assertTrue(tokens!!.issued.refresh == "refresh-canary-2")
        assertTrue(access() == "access-canary-2")
        assertEquals(1, server.tokenRequests.size)
    }

    @Test
    fun `retry deadline survives a cold read without falling back to disk access`() {
        connect(expiresIn = Duration.ofMinutes(1))
        server.onRefresh = { it.reply(503, "") }
        assertTrue(access() == "access-canary-1")
        val other = home.resolve("cold")
        Files.createDirectory(other)
        Files.copy(dir.resolve("credentials.json"), other.resolve("credentials.json"))
        val cold = CredentialFile { other }
        assertNull(cold.read()!!.tokens!!.issued.access)
        assertRefused(AccessRefusal.TRY_LATER) { access(file = cold) }
        assertEquals(1, server.tokenRequests.size)
        clock.advance(Duration.ofMinutes(1))
        server.onRefresh = { with(server) { it.replyTokens() } }
        assertTrue(access(file = cold) == "access-canary-2")
        assertEquals(2, server.tokenRequests.size)
    }

    @Test
    fun `expiring token is refreshed and both tokens are replaced`() {
        connect(expiresIn = Duration.ofMinutes(4))
        assertEquals("access-canary-2", access())

        assertEquals(
            mapOf(
                "grant_type" to "refresh_token", "client_id" to FakeAuthServer.CLIENT_ID,
                "refresh_token" to "refresh-canary-1", "resource" to server.endpoints.api,
            ),
            server.tokenRequests.single(),
        )
        assertEquals(listOf("content-foundry"), server.userAgents)
        val saved = tokens!!
        assertEquals("refresh-canary-2", saved.issued.refresh)
        assertEquals(clock.now.plusSeconds(3600), saved.issued.expiresAt)
        assertNull(saved.refreshStartedAt)
        assertNotNull(store.find()!!.lastRefreshedAt)
        assertEquals("access-canary-2", access())
        assertEquals(1, server.tokenRequests.size)
    }

    @Test
    fun `restarted process continues with the last stored refresh token`() {
        connect(expiresIn = Duration.ZERO)
        access()
        clock.advance(Duration.ofHours(1))

        val restarted = access(file = CredentialFile { dir })
        assertEquals("access-canary-3", restarted)
        assertEquals(listOf("refresh-canary-1", "refresh-canary-2"), server.tokenRequests.map { it["refresh_token"] })
    }

    @Test
    fun `refresh response may leave out the scope and the refresh token`() {
        connect(expiresIn = Duration.ZERO)
        server.scope = null
        server.onRefresh = { with(server) { it.replyTokens { body -> body -= "refresh_token" } } }
        assertEquals("access-canary-2", access())
        assertEquals("refresh-canary-1", tokens!!.issued.refresh)
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused"],
    )
    fun `rejected refresh token needs a new login`(code: String) {
        connect(expiresIn = Duration.ofMinutes(1))
        server.onRefresh = { it.reply(400, """{"error":"$code","error_description":"canary"}""") }
        assertNeedsRelogin()
    }

    @ParameterizedTest
    @ValueSource(strings = ["lost", "timeout", "truncated", "text", "array", "no access", "no lifetime", "short lifetime", "long lifetime", "mac", "too large", "no plan"])
    fun `unknown refresh result needs a new login`(case: String) {
        connect(expiresIn = Duration.ofMinutes(1))
        val stop = CountDownLatch(1)
        fun tokensWith(change: (MutableMap<String, Any?>) -> Unit): (HttpExchange) -> Unit =
            { with(server) { it.replyTokens(change = change) } }
        server.onRefresh = when (case) {
            "lost" -> { exchange -> exchange.close() }
            "timeout" -> { _ -> stop.await() }
            "truncated" -> { exchange ->
                exchange.sendResponseHeaders(200, 1000)
                exchange.responseBody.write("""{"access_token":"canary"""".toByteArray())
                exchange.responseBody.flush()
            }
            "text" -> { exchange -> exchange.reply(200, "canary") }
            "array" -> { exchange -> exchange.reply(200, """["canary"]""") }
            "no access" -> tokensWith { it -= "access_token" }
            "no lifetime" -> tokensWith { it -= "expires_in" }
            "short lifetime" -> tokensWith { it["expires_in"] = 59 }
            "long lifetime" -> tokensWith { it["expires_in"] = Long.MAX_VALUE }
            "mac" -> tokensWith { it["token_type"] = "mac" }
            "too large" -> tokensWith { it["extra"] = "a".repeat(1024 * 1024) }
            else -> tokensWith { it["scope"] = "openid profile" }
        }
        val quick = OAuthClient(server.endpoints, clock, requestTimeout = Duration.ofSeconds(if (case == "timeout") 3 else 30))
        try {
            assertNeedsRelogin(ChatGptAccess(store, file, quick, clock))
        } finally {
            stop.countDown()
        }
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = ["503 | {\"error\":\"server_error\"}", "429 | canary", "408 | ''", "400 | {\"error\":\"canary_other\"}", "401 | ''", "302 | ''"],
    )
    fun `temporary failure keeps the tokens and waits a minute`(status: Int, body: String) {
        connect(expiresIn = Duration.ofMinutes(4))
        server.onRefresh = {
            it.responseHeaders.add("Location", "${server.base}/token")
            it.reply(status, body)
        }
        repeat(2) { assertEquals("access-canary-1", access(), "아직 유효한 토큰은 쓴다") }
        clock.advance(Duration.ofSeconds(59))
        assertEquals("access-canary-1", access())
        assertEquals(1, server.requests.get())
        assertEquals(ConnectionStatus.CONNECTED, store.find()!!.status)

        clock.advance(Duration.ofSeconds(1))
        server.onRefresh = { with(server) { it.replyTokens() } }
        assertEquals("access-canary-2", access())
        assertEquals("refresh-canary-1", server.tokenRequests.last()["refresh_token"])
        assertNull(tokens!!.retryAt)
    }

    /** 상태를 받았으면 거절이라는 답은 온 것이다. */
    @ParameterizedTest
    @ValueSource(strings = ["cut", "late"])
    fun `refusal with a broken body keeps the tokens`(case: String) {
        connect(expiresIn = Duration.ofMinutes(4))
        val stop = CountDownLatch(1)
        server.onRefresh = {
            it.sendResponseHeaders(503, 1000)
            it.responseBody.write("canary".toByteArray())
            it.responseBody.flush()
            if (case == "late") stop.await()
        }
        try {
            assertEquals("access-canary-1", access(auth = OAuthClient(server.endpoints, clock, requestTimeout = Duration.ofSeconds(3))))
        } finally {
            stop.countDown()
        }
        assertEquals(1, server.tokenRequests.size)
        assertEquals("refresh-canary-1", tokens!!.issued.refresh)
        assertNotNull(tokens!!.retryAt)
    }

    @ParameterizedTest
    @CsvSource("60, 30", "299, 149", "600, 300", "3600, 3300")
    fun `new token is used for at least half of its life`(lifetime: Int, usable: Long) {
        connect(expiresIn = Duration.ZERO)
        server.onRefresh = { with(server) { it.replyTokens { body -> body["expires_in"] = lifetime } } }
        assertEquals("access-canary-2", access())
        clock.advance(Duration.ofSeconds(usable))
        assertEquals("access-canary-2", access(file = CredentialFile { dir }), "파일에 적힌 값으로 정한다")
        assertEquals(1, server.tokenRequests.size)
        clock.advance(Duration.ofSeconds(1))
        assertEquals("access-canary-3", access())
    }

    @Test
    fun `temporary failure after expiry gives nothing`() {
        connect(expiresIn = Duration.ZERO)
        server.onRefresh = { it.reply(503, "") }
        repeat(2) { assertRefused(AccessRefusal.TRY_LATER) { access() } }
        assertEquals(1, server.tokenRequests.size)
        assertEquals("refresh-canary-1", tokens!!.issued.refresh)
    }

    @Test
    fun `request that never left keeps the tokens`() {
        connect(expiresIn = Duration.ZERO)
        val loopback = InetAddress.getByName("127.0.0.1")
        val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        assertRefused(AccessRefusal.TRY_LATER) { access(auth = OAuthClient(FakeAuthServer.endpoints("http://127.0.0.1:$closedPort"), clock)) }

        clock.advance(Duration.ofMinutes(1))
        // TLS 협상 중에 끊는다
        ServerSocket(0, 1, loopback).use { socket ->
            Thread.startVirtualThread { runCatching { socket.accept().close() } }
            assertRefused(AccessRefusal.TRY_LATER) {
                access(auth = OAuthClient(FakeAuthServer.endpoints("https://127.0.0.1:${socket.localPort}"), clock))
            }
        }
        clock.advance(Duration.ofMinutes(1))
        assertEquals("access-canary-2", access())
    }

    @Test
    fun `unsaved refresh token is never handed out`() {
        connect(expiresIn = Duration.ofMinutes(1))
        val full = object : TokenFile by file {
            override fun write(credentials: Credentials) {
                // 갱신 표시는 적고 새 토큰은 적지 못한다
                if (credentials.tokens?.refreshStartedAt == null) throw ConnectionException("디스크가 가득 찼습니다")
                file.write(credentials)
            }
        }
        val failure = assertThrows(ConnectionException::class.java) { access(file = full) }
        assertNoSecret(failure)
        assertNotNull(tokens!!.refreshStartedAt)
        assertNull(tokens!!.issued.access)
        assertFalse("access" in Files.readString(dir.resolve("credentials.json")))
        assertEquals(1, server.tokenRequests.size)
        assertNeedsRelogin()
    }

    @Test
    fun `interrupted refresh is not sent again`() {
        connect(expiresIn = Duration.ofMinutes(1))
        val received = CountDownLatch(1)
        val stop = CountDownLatch(1)
        server.onRefresh = { received.countDown(); stop.await() }
        Executors.newSingleThreadExecutor().use { pool ->
            val call = pool.submit(Callable { access() })
            assertTrue(received.await(30, SECONDS))
            pool.shutdownNow()
            assertThrows(ExecutionException::class.java) { call.get(30, SECONDS) }
        }
        stop.countDown()
        assertNeedsRelogin()
    }

    @Test
    fun `tokens that cannot be deleted are still not used`() {
        connect(expiresIn = Duration.ofMinutes(1))
        server.onRefresh = { it.reply(400, """{"error":"invalid_grant"}""") }
        val stuck = object : TokenFile by file {
            override fun clearTokens() = throw ConnectionException("지울 수 없습니다")
        }
        repeat(2) { assertRefused(AccessRefusal.RELOGIN_REQUIRED) { access(file = stuck) } }
        assertEquals(ConnectionStatus.RELOGIN_REQUIRED, store.find()!!.status)
        assertEquals(1, server.tokenRequests.size)
    }

    @Test
    fun `database failure after the refresh changes nothing for the caller`(output: CapturedOutput) {
        connect(expiresIn = Duration.ZERO)
        store.failing = "markRefreshed"
        assertEquals("access-canary-2", access())
        assertTrue("DB 에 적지 못했습니다(DataAccessResourceFailureException)" in output.all)

        clock.advance(Duration.ofHours(1))
        store.failing = "requireRelogin"
        server.onRefresh = { it.reply(400, """{"error":"invalid_grant"}""") }
        assertRefused(AccessRefusal.RELOGIN_REQUIRED) { access() }
        // 토큰은 이미 지웠다. 다음 호출이 DB 를 맞춘다
        store.failing = null
        assertRefused(AccessRefusal.RELOGIN_REQUIRED) { access() }
        assertEquals(ConnectionStatus.RELOGIN_REQUIRED, store.find()!!.status)
        assertEquals(2, server.tokenRequests.size)
    }

    @Test
    fun `tokens of another connection are not used`() {
        connect()
        store.connect(UUID.randomUUID(), owner.userId)
        assertRefused(AccessRefusal.NOT_CONNECTED) { access() }
        assertEquals(ConnectionStatus.CONNECTED, store.find()!!.status, "로그인이 끝나는 중일 수 있어 바꾸지 않는다")
        assertNotNull(tokens)
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `missing or damaged token file does not change the database`() {
        val connectionId = connect(expiresIn = Duration.ZERO)
        store.consentToScheduledUse(connectionId)
        // 볼륨이 빠졌거나 폴더를 잘못 적었다
        val unmounted = home.resolve("unmounted/chatgpt")
        assertRefused(AccessRefusal.NOT_CONNECTED) { access(file = CredentialFile { unmounted }) }
        assertFalse(Files.exists(unmounted), "빈 폴더를 만들지 않는다")
        val path = dir.resolve("credentials.json")
        val saved = Files.readString(path)
        Files.writeString(path, saved.dropLast(5))
        assertRefused(AccessRefusal.NOT_CONNECTED) { access() }
        // 잠금을 기다리는 동안 없어졌다
        Files.writeString(path, saved)
        val vanishing = object : TokenFile by file {
            override fun <T> locked(wait: Duration, action: () -> T): T {
                Files.delete(path)
                return file.locked(wait, action)
            }
        }
        assertRefused(AccessRefusal.NOT_CONNECTED) { access(file = vanishing) }

        store.find()!!.let { assertEquals(ConnectionStatus.CONNECTED, it.status) }
        assertNotNull(store.find()!!.scheduledUseConsentedAt)
        assertEquals(0, server.requests.get())
        Files.writeString(path, saved)
        assertEquals("access-canary-2", access(purpose = UsePurpose.SCHEDULED_JOB))
    }

    /** 갱신을 기다리는 동안 바뀐 권한. */
    @ParameterizedTest
    @CsvSource("consent, CONSENT_REQUIRED", "owner, OWNER_INACTIVE", "disconnected, NOT_CONNECTED", "replaced, NOT_CONNECTED")
    fun `permission is checked again after the refresh`(change: String, expected: AccessRefusal) {
        val connectionId = connect(expiresIn = Duration.ZERO)
        store.consentToScheduledUse(connectionId)
        server.onRefresh = {
            when (change) {
                "consent" -> store.withdrawScheduledUse(connectionId)
                "owner" -> store.ownerActive = false
                "disconnected" -> store.disconnect(connectionId, RemoteRevocation.UNCONFIRMED)
                else -> UUID.randomUUID().let { next ->
                    store.connect(next, owner.userId)
                    store.consentToScheduledUse(next)
                }
            }
            with(server) { it.replyTokens() }
        }
        assertRefused(expected) { access(purpose = UsePurpose.SCHEDULED_JOB) }
        assertEquals("refresh-canary-2", tokens!!.issued.refresh, "갱신한 토큰은 잃지 않는다")
    }

    @Test
    fun `refused callers cause no request`() {
        assertRefused(AccessRefusal.NOT_CONNECTED) { access() }
        val connectionId = connect(expiresIn = Duration.ZERO)
        assertRefused(AccessRefusal.NOT_OWNER) { access(requestedBy = UUID.randomUUID()) }
        assertRefused(AccessRefusal.CONSENT_REQUIRED) { access(purpose = UsePurpose.SCHEDULED_JOB) }
        store.ownerActive = false
        UsePurpose.entries.forEach { assertRefused(AccessRefusal.OWNER_INACTIVE) { access(purpose = it) } }
        store.ownerActive = true
        store.disconnect(connectionId, RemoteRevocation.UNCONFIRMED)
        assertRefused(AccessRefusal.NOT_CONNECTED) { access() }
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `scheduled use follows the consent`() {
        val connectionId = connect()
        store.consentToScheduledUse(connectionId)
        assertEquals("access-canary-1", access(purpose = UsePurpose.SCHEDULED_JOB))
        assertRefused(AccessRefusal.NOT_OWNER) { access(requestedBy = UUID.randomUUID(), purpose = UsePurpose.SCHEDULED_JOB) }
        store.withdrawScheduledUse(connectionId)
        assertRefused(AccessRefusal.CONSENT_REQUIRED) { access(purpose = UsePurpose.SCHEDULED_JOB) }
        assertEquals("access-canary-1", access())
    }

    @Test
    fun `call inside a transaction is a bug`() {
        connect()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        try {
            assertThrows(IllegalStateException::class.java) { access() }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }
    }

    @Test
    fun `threads of one process refresh once`() {
        connect(expiresIn = Duration.ZERO)
        val barrier = CyclicBarrier(4)
        Executors.newFixedThreadPool(4).use { pool ->
            val results = List(4) { pool.submit(Callable { barrier.await(); access(file = CredentialFile { dir }) }) }.map { it.get() }
            assertEquals(setOf("access-canary-2"), results.toSet())
        }
        assertEquals(1, server.tokenRequests.size)
    }

    private fun access(
        requestedBy: UUID = owner.userId,
        purpose: UsePurpose = UsePurpose.USER_REQUEST,
        file: TokenFile = this.file,
        auth: OAuthClient = OAuthClient(server.endpoints, clock),
    ): String = ChatGptAccess(store, file, auth, clock).accessToken(requestedBy, purpose)

    /** 아직 유효한 access token 도 주지 않고, 다시 불러도 요청이 늘지 않는다. */
    private fun assertNeedsRelogin(access: ChatGptAccess = ChatGptAccess(store, file, OAuthClient(server.endpoints, clock), clock)) {
        store.consentToScheduledUse(store.find()!!.connectionId)
        repeat(2) { assertRefused(AccessRefusal.RELOGIN_REQUIRED) { access.accessToken(owner.userId, UsePurpose.USER_REQUEST) } }
        assertEquals(1, server.tokenRequests.size)
        assertNull(tokens)
        assertEquals(FakeAuthServer.CLIENT_ID, file.read()!!.clientId, "등록 정보는 남긴다")
        val connection = store.find()!!
        assertEquals(ConnectionStatus.RELOGIN_REQUIRED, connection.status)
        assertNull(connection.scheduledUseConsentedAt)
        // 시간이 지나도 다시 보내지 않는다
        clock.advance(Duration.ofHours(1))
        assertRefused(AccessRefusal.RELOGIN_REQUIRED) { access.accessToken(owner.userId, UsePurpose.USER_REQUEST) }
        assertEquals(1, server.tokenRequests.size)
    }

    private fun assertRefused(expected: AccessRefusal, call: () -> String) {
        val failure = assertThrows(AccessRefusedException::class.java) { call() }
        assertEquals(expected, failure.refusal)
        assertNoSecret(failure)
    }
}
