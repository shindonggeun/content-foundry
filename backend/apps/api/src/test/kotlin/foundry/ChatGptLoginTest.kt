package foundry

import foundry.adapter.chatgpt.OAuthClient
import foundry.adapter.chatgpt.OAuthSignIn
import foundry.adapter.security.BcryptPasswordHasher
import foundry.application.connection.ChatGptConnections
import foundry.application.connection.ChatGptLogin
import foundry.application.connection.ConnectionException
import foundry.application.connection.ConnectionStatus
import foundry.application.connection.Credentials
import foundry.application.connection.IssuedTokens
import foundry.application.connection.StoredTokens
import foundry.application.connection.TokenFile
import foundry.cli.runChatGpt
import foundry.support.ChatGptFixture
import foundry.support.FakeAuthServer
import foundry.support.FakeAuthServer.Companion.fetch
import foundry.support.FakeAuthServer.Companion.redirect
import foundry.support.FakeAuthServer.Companion.signIn
import foundry.support.FakeAuthStore
import foundry.support.TestUser
import foundry.support.store
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.context.support.GenericApplicationContext
import org.springframework.transaction.support.TransactionOperations
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** `chatgpt` 명령을 가짜 인증 서버와 브라우저로 실행한다. 앱 기동은 [RoleStartupTest] 가 본다. */
class ChatGptLoginTest : ChatGptFixture() {
    private val passwords = BcryptPasswordHasher()
    private val users = FakeAuthStore()
    private val admin: TestUser = users.addUser(passwords, admin = true)
    private val captured = ByteArrayOutputStream()
    private val output get() = captured.toString(Charsets.UTF_8)

    @AfterEach
    fun `command output has no secrets`() {
        assertFalse("canary" in output || "urn:uuid:" in output, output)
    }

    @Test
    fun `first login registers the app and stores the connection`() {
        assertEquals(0, login(), output)

        val authorize = server.authorizeRequests.single()
        assertEquals("dynamic_agent_client", authorize["client_id"])
        assertEquals("Content Foundry", authorize["agent_name_hint"])
        assertEquals("code", authorize["response_type"])
        assertEquals("S256", authorize["code_challenge_method"])
        assertEquals("openid profile email offline_access resource.invoke chatgpt.tokens.use.direct", authorize["scope"])
        assertEquals(server.endpoints.api, authorize["resource"])
        assertTrue(authorize.getValue("redirect_uri").matches(Regex("http://127\\.0\\.0\\.1:\\d+/auth/callback")))

        val saved = file.read()!!
        assertEquals(FakeAuthServer.CLIENT_ID, saved.clientId)
        assertEquals(authorize["ext_agent_host_id"], saved.hostId)
        val connection = store.find()!!
        assertEquals(saved.tokens!!.connectionId, connection.connectionId)
        assertEquals(listOf(ConnectionStatus.CONNECTED, admin.id), listOf(connection.status, connection.connectedBy))
        val event = audit.events.single()
        assertEquals(
            listOf(admin.id, null, "PROVIDER_CONNECTED", "PROVIDER_CONNECTION", connection.connectionId),
            listOf(event.actorId, event.channelId, event.action, event.entityType, event.entityId),
        )
        UUID.fromString(event.traceId)
        val content = Files.readString(dir.resolve("credentials.json"))
        listOf("user-canary", "canary@example.test", "id_token", "dynamic_agent_client").forEach { assertFalse(it in content, it) }
        assertTrue(server.revokeRequests.isEmpty())
    }

    @Test
    fun `status and logout tell only the state`() {
        assertEquals(0, run("status"))
        assertTrue(output.startsWith("연결: 안 됨"), output)
        login()
        captured.reset()
        assertEquals(0, run("status"))
        assertTrue(output.startsWith("연결: 됨") && "예약 작업 동의: 꺼짐" in output, output)

        assertEquals(0, logout(), output)
        assertNull(tokens)
        server.revokeStatus = 500
        login()
        assertEquals(1, logout())
        assertTrue("ChatGPT 설정에서 이 앱의 연결을 끊으세요" in output)
        assertEquals(listOf("PROVIDER_CONNECTED", "PROVIDER_DISCONNECTED"), audit.actions.distinct())
        captured.reset()
        assertEquals(0, run("status"))
        assertTrue("원격 해지: 확인하지 못함" in output, output)
    }

    @Test
    fun `later login reuses the registration`() {
        login()
        val first = file.read()!!
        logout()
        assertEquals(0, login(), output)

        val authorize = server.authorizeRequests.last()
        assertEquals(FakeAuthServer.CLIENT_ID, authorize["client_id"])
        assertNull(authorize["agent_name_hint"])
        assertEquals(first.hostId, authorize["ext_agent_host_id"])
        assertEquals(first.hostId, file.read()!!.hostId)
    }

    @Test
    fun `login refuses to replace a live connection`() {
        connect()
        assertEquals(1, login())
        assertTrue("먼저 chatgpt logout" in output)
        assertEquals(0, server.requests.get())
        assertEquals("access-canary-1", tokens!!.issued.access)
    }

    /** 중단된 갱신, 다른 연결의 토큰, 재로그인 상태에 남은 토큰. */
    @ParameterizedTest
    @ValueSource(strings = ["interrupted refresh", "other connection", "relogin", "no row"])
    fun `leftover token is revoked once and replaced`(case: String) {
        when (case) {
            "interrupted refresh" -> connect(refreshStartedAt = clock.now)
            "other connection" -> connect().also { store.connect(UUID.randomUUID(), owner.userId) }
            "relogin" -> store.requireRelogin(connect())
            else -> file.store(UUID.randomUUID(), server, clock.now)
        }
        // 해지하지 못해도 새로 로그인한다
        server.revokeStatus = 500
        assertEquals(0, login(), output)
        assertEquals(listOf("refresh-canary-1"), server.revokeRequests.map { it["token"] })
        assertEquals("access-canary-2", tokens!!.issued.access)
        assertEquals(tokens!!.connectionId, store.find()!!.connectionId)
        assertEquals(ConnectionStatus.CONNECTED, store.find()!!.status)
    }

    @Test
    fun `damaged file does not block a new login`() {
        connect()
        Files.writeString(dir.resolve("credentials.json"), """{"tokens":"canary""")
        assertEquals(0, login(), output)
        assertNotNull(tokens)
    }

    @Test
    fun `login finished elsewhere is kept and the new one is revoked`() {
        val exit = login { start ->
            val connectionId = UUID.randomUUID()
            val other = StoredTokens(connectionId, IssuedTokens("other", "other", clock.now))
            file.locked(WAIT) { file.write(Credentials("host", "client", other)) }
            store.connect(connectionId, owner.userId)
            signIn(start)
        }
        assertEquals(1, exit)
        assertEquals("other", tokens!!.issued.access)
        assertEquals(owner.userId, store.find()!!.connectedBy)
        assertRevoked()
    }

    @ParameterizedTest
    @ValueSource(strings = ["nonce", "aud", "iss", "exp", "signature", "none", "HS256"])
    fun `unverified id token is not stored and is revoked`(broken: String) {
        when (broken) {
            "signature" -> server.idToken = { claims -> FakeAuthServer.signed("RS256", claims).dropLast(8) + "AAAAAAAA" }
            "none", "HS256" -> server.idToken = { claims -> FakeAuthServer.signed(broken, claims) }
            "exp" -> server.claims = { it + ("exp" to 1_000) }
            else -> server.claims = { it + (broken to "other") }
        }
        assertEquals(1, login())
        assertTrue("ID 토큰 검증에 실패했습니다" in output, output)
        assertNotConnected()
        assertRevoked()
    }

    @Test
    fun `ES256 id token is accepted`() {
        server.idToken = { FakeAuthServer.signed("ES256", it) }
        assertEquals(0, login(), output)
    }

    @ParameterizedTest
    @ValueSource(strings = ["other scope", "no scope"])
    fun `login without the plan scope is not a connection`(case: String) {
        server.scope = if (case == "no scope") null else "openid profile"
        assertEquals(1, login())
        assertTrue("플랜 사용 권한" in output)
        assertNotConnected()
        assertRevoked()
    }

    @Test
    fun `incomplete token response is revoked`() {
        server.onExchange = { exchange, idToken -> with(server) { exchange.replyTokens(idToken) { it["token_type"] = "mac" } } }
        assertEquals(1, login())
        assertNotConnected()
        assertRevoked()
        assertTrue("받은 토큰은 해지했습니다" in output)
    }

    @ParameterizedTest
    @ValueSource(strings = ["connect", "audit", "file", "revoke"])
    fun `login that cannot be stored is revoked and deleted`(failing: String) {
        var target: TokenFile = file
        when (failing) {
            "audit" -> audit.failing = "PROVIDER_CONNECTED"
            "file" -> target = object : TokenFile by file {
                override fun write(credentials: Credentials) {
                    file.write(credentials)
                    if (credentials.tokens != null) throw ConnectionException("디스크가 가득 찼습니다")
                }
            }
            else -> store.failing = "connect"
        }
        if (failing == "revoke") server.revokeStatus = 500
        assertEquals(1, login(file = target))
        assertNull(tokens)
        assertRevoked()
        assertEquals(emptyList<String>(), audit.actions)
        assertTrue(if (failing == "revoke") "해지를 확인하지 못했습니다" in output else "해지했습니다" in output, output)
    }

    @Test
    fun `start address cannot be guessed`() {
        val statuses = mutableListOf<Int>()
        login { start ->
            statuses += fetch(start.resolve("/auth/start")).statusCode()
            statuses += fetch(start.resolve("/auth/start/wrong")).statusCode()
            signIn(start)
        }
        assertEquals(listOf(404, 404), statuses)
    }

    @Test
    fun `callback ignores wrong state, path and method and keeps waiting`() {
        val statuses = mutableListOf<Int>()
        val exit = login { start ->
            val authorize = redirect(start)
            val callback = start.resolve("/auth/callback")
            statuses += fetch(URI("$callback?code=canary&state=wrong")).statusCode()
            statuses += fetch(callback).statusCode()
            statuses += fetch(start.resolve("/other")).statusCode()
            val real = redirect(authorize)
            statuses += fetch(real, "POST").statusCode()
            statuses += fetch(URI("$real&state=wrong")).statusCode()
            val landing = fetch(real)
            statuses += landing.statusCode()
            assertFalse("canary" in landing.body())
        }
        assertEquals(listOf(400, 400, 404, 404, 400, 200), statuses)
        assertEquals(0, exit, output)
    }

    @Test
    fun `wrong state alone ends in a timeout without a token request`() {
        server.callback = { mapOf("code" to FakeAuthServer.CODE, "state" to "wrong", "client_id" to FakeAuthServer.CLIENT_ID) }
        assertEquals(1, login(loginTimeout = Duration.ofMillis(500)))
        assertTrue("시간 안에 로그인 결과를 받지 못했습니다" in output)
        assertTrue(server.tokenRequests.isEmpty())
    }

    @Test
    fun `denied login stops before the token request`() {
        server.callback = { mapOf("error" to "access_denied", "error_description" to "canary", "state" to it.getValue("state")) }
        assertEquals(1, login())
        assertTrue("연결을 거부했습니다" in output)
        assertTrue(server.tokenRequests.isEmpty())
    }

    @Test
    fun `missing or different client id fails before the token request`() {
        fun answer(clientId: String?) {
            server.callback = { authorize ->
                buildMap {
                    put("code", FakeAuthServer.CODE)
                    put("state", authorize.getValue("state"))
                    clientId?.let { put("client_id", it) }
                }
            }
        }
        listOf(null, "dynamic_agent_client", "canary client").forEach {
            answer(it)
            assertEquals(1, login())
        }
        // 이미 등록했으면 저장된 값과 같아야 한다
        file.locked(WAIT) { file.write(Credentials("host", FakeAuthServer.CLIENT_ID, null)) }
        answer("oaiapp_canary_other")
        assertEquals(1, login())
        assertTrue("저장된 값과 다릅니다" in output)
        assertTrue(server.tokenRequests.isEmpty())
    }

    @Test
    fun `given port is the only port`() {
        ServerSocket(0, 1, LOOPBACK).use { busy ->
            assertEquals(1, run("login", "--login-id", admin.loginId, "--port", "${busy.localPort}"))
            assertTrue("${busy.localPort} 포트를 열 수 없습니다" in output, output)
            assertTrue(server.authorizeRequests.isEmpty())
        }
        val free = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        assertEquals(0, run("login", "--login-id", admin.loginId, "--port", "$free"), output)
        assertEquals("http://127.0.0.1:$free/auth/callback", server.authorizeRequests.single()["redirect_uri"])
    }

    @Test
    fun `busy default port falls back to a free one`() {
        // 다른 프로그램이 이미 쓰고 있으면 열리지 않지만 결과는 같다
        val busy = runCatching { ServerSocket(1455, 1, LOOPBACK) }.getOrNull()
        try {
            assertEquals(0, login(), output)
            assertFalse(":1455/" in server.authorizeRequests.single().getValue("redirect_uri"))
        } finally {
            busy?.close()
        }
    }

    @Test
    fun `only an active admin can log in or out`() {
        connect()
        val refused = listOf(TestUser.random(), users.addUser(passwords), users.addUser(passwords, admin = true, enabled = false))
        refused.forEach { user ->
            assertEquals(1, run("login", "--login-id", user.loginId))
            assertEquals(1, run("logout", "--login-id", user.loginId))
        }
        assertEquals(0, server.requests.get())
        assertNotNull(tokens)
    }

    @Test
    fun `database is checked before the browser opens`() {
        store.failing = "find"
        assertEquals(1, login { error("브라우저를 열면 안 된다") })
        assertTrue("DB 를 읽거나 쓰지 못했습니다" in output, output)
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `wrong arguments and CI stop before the app starts`() {
        val id = admin.loginId
        listOf(
            "", "refresh", "login", "login --login-id", "login --login-id $id --login-id $id", "login --login-id $id --port",
            "login --login-id $id --port 0", "login --login-id $id --port 65536", "login --login-id $id --port x",
            "login --login-id $id --spring.profiles.active api", "status --login-id $id", "logout", "logout --login-id $id --port 1455",
        ).forEach { line ->
            assertEquals(2, withoutApp(line.split(" ").filter { it.isNotEmpty() }), line)
        }
        assertTrue("chatgpt login --login-id" in output)
        listOf("login --login-id $id", "status", "logout --login-id $id").forEach {
            assertEquals(3, withoutApp(it.split(" "), mapOf("CI" to "true")), it)
        }
    }

    private fun withoutApp(args: List<String>, env: Map<String, String> = emptyMap()) =
        runChatGpt(args, env, PrintStream(captured, true, Charsets.UTF_8), { error("브라우저") }, { error("앱을 띄우면 안 된다") })

    private fun login(file: TokenFile = this.file, loginTimeout: Duration = WAIT, browser: (URI) -> Unit = ::signIn) =
        run("login", "--login-id", admin.loginId.uppercase(), file = file, loginTimeout = loginTimeout, browser = browser)

    private fun logout() = run("logout", "--login-id", admin.loginId)

    private fun run(
        vararg args: String,
        file: TokenFile = this.file,
        loginTimeout: Duration = WAIT,
        browser: (URI) -> Unit = ::signIn,
    ): Int {
        val client = OAuthClient(server.endpoints, clock)
        val signIn = OAuthSignIn(server.endpoints, client, loginTimeout, Clock.systemUTC())
        val transactions = TransactionOperations.withoutTransaction()
        val context = GenericApplicationContext()
        context.beanFactory.registerSingleton("connections", ChatGptConnections(store, file, client, users, audit, transactions, clock))
        context.beanFactory.registerSingleton("login", ChatGptLogin(store, file, client, signIn, audit, transactions))
        context.refresh()
        return runChatGpt(args.toList(), emptyMap(), PrintStream(captured, true, Charsets.UTF_8), browser) { context }
    }

    private fun assertNotConnected() {
        assertNull(store.find())
        assertNull(tokens)
        assertEquals(emptyList<String>(), audit.actions)
    }

    private fun assertRevoked() = assertEquals(listOf("refresh-canary-1"), server.revokeRequests.map { it["token"] })

    private companion object {
        val WAIT: Duration = Duration.ofSeconds(10)
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
    }
}
