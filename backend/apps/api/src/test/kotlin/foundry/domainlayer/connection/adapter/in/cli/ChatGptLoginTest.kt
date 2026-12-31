package foundry.domainlayer.connection.adapter.`in`.cli

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.auth.application.service.LockedSessions
import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthSignIn
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.application.service.ChatGptConnections
import foundry.domainlayer.connection.application.service.ChatGptLogin
import foundry.domainlayer.connection.application.service.ChatGptOperator
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.IssuedTokens
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.connection.domain.model.StoredTokens
import foundry.support.ChatGptFixture
import foundry.support.FakeAuthServer
import foundry.support.FakeAuthServer.Companion.fetch
import foundry.support.FakeAuthServer.Companion.redirect
import foundry.support.FakeAuthServer.Companion.signIn
import foundry.support.FakeAuthStore
import foundry.support.TestUser
import foundry.support.reply
import foundry.support.store
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.context.support.GenericApplicationContext
import org.springframework.transaction.support.TransactionOperations
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.Charset
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** `chatgpt` 명령을 가짜 인증 서버와 브라우저로 실행한다. 앱 기동은 `RoleStartupTest` 가 본다. */
class ChatGptLoginTest : ChatGptFixture() {
    private val passwords = BcryptPasswordHasher()
    private val users = FakeAuthStore()
    private val admin: TestUser = users.addUser(passwords, admin = true)
    private val captured = ByteArrayOutputStream()
    private val output get() = captured.toString(Charsets.UTF_8)

    private val tokenMarker = "redaction-login-token-731"
    private val accountMarker = "redaction-login-account-824"
    private val conversationMarker = "redaction-login-conversation-956"

    // 출력 자체를 실패 메시지로 넘기면 회귀가 발생한 순간 CI 보고서에 그대로 남는다.
    private fun assertRedacted(text: String) {
        assertFalse(tokenMarker in text, "로그인 토큰 노출")
        assertFalse(accountMarker in text, "로그인 계정 식별자 노출")
        assertFalse(conversationMarker in text, "로그인 응답의 대화 원문 노출")
    }

    @AfterEach
    fun `command output has no secrets`(log: CapturedOutput) {
        assertFalse("canary" in output || "urn:uuid:" in output)
        assertRedacted(output)
        assertRedacted(log.all)
    }

    @Test
    fun `login redaction failures omit the captured output from diagnostics`() {
        for (marker in listOf(tokenMarker, accountMarker, conversationMarker)) {
            val failure = assertThrows<AssertionError> { assertRedacted("로그인 실패 $marker") }
            assertRedacted(failure.stackTraceToString())
        }
    }

    @Test
    fun `first login registers the app and stores the connection`() {
        assertEquals(0, login())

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
        listOf("user-canary", "canary@example.test", "id_token", "dynamic_agent_client").forEach { assertFalse(it in content, "인증 파일에 불필요한 정보가 남았습니다") }
        assertTrue(server.revokeRequests.isEmpty())
    }

    @Test
    fun `status and logout tell only the state`() {
        assertEquals(0, run("status"))
        assertTrue(output.startsWith("연결: 안 됨"))
        login()
        captured.reset()
        assertEquals(0, run("status"))
        assertTrue(output.startsWith("연결: 됨") && "예약 작업 동의: 꺼짐" in output)

        assertEquals(0, logout())
        assertNull(tokens)
        server.revokeStatus = 500
        login()
        assertEquals(1, logout())
        assertTrue("ChatGPT 설정에서 이 앱의 연결을 끊으세요" in output)
        assertEquals(listOf("PROVIDER_CONNECTED", "PROVIDER_DISCONNECTED"), audit.actions.distinct())
        captured.reset()
        assertEquals(0, run("status"))
        assertTrue("원격 해지: 확인하지 못함" in output)
    }

    @Test
    fun `later login reuses the registration`() {
        login()
        val first = file.read()!!
        logout()
        assertEquals(0, login())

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

    /** 같은 연결이 남긴 토큰. */
    @ParameterizedTest
    @ValueSource(strings = ["interrupted refresh", "relogin", "undeleted logout"])
    fun `leftover token is revoked once and replaced`(case: String, log: CapturedOutput) {
        when (case) {
            "interrupted refresh" -> connect(refreshStartedAt = clock.now)
            "relogin" -> store.requireRelogin(connect())
            else -> store.disconnect(connect(), RemoteRevocation.UNCONFIRMED)
        }
        // 해지하지 못해도 새로 로그인한다. 갱신이 중간에 끝났으면 해지에 성공해도 새 토큰은 모른다
        if (case != "interrupted refresh") server.revokeStatus = 500
        assertEquals(0, login())
        assertEquals(listOf("refresh-canary-1"), server.revokeRequests.map { it["token"] })
        assertEquals("access-canary-2", tokens!!.issued.access)
        assertEquals(tokens!!.connectionId, store.find()!!.connectionId)
        assertEquals(ConnectionStatus.CONNECTED, store.find()!!.status)
        assertTrue("앞서 남은 토큰의 원격 해지를 확인하지 못했습니다" in log.all)
    }

    /** 같은 OS 사용자가 다른 환경에서 쓰는 토큰일 수 있다. */
    @ParameterizedTest
    @ValueSource(strings = ["other connection", "disconnected", "no row"])
    fun `token of another connection stops the login and is kept`(case: String) {
        if (case != "no row") store.connect(UUID.randomUUID(), owner.userId)
        if (case == "disconnected") store.disconnect(store.find()!!.connectionId, RemoteRevocation.CONFIRMED)
        val other = UUID.randomUUID()
        file.store(other, server, clock.now)
        assertEquals(1, login { error("브라우저를 열면 안 된다") })
        assertTrue("CHATGPT_TOKEN_DIR" in output && "chatgpt logout" in output)
        assertEquals(other, tokens!!.connectionId)
        assertEquals(0, server.requests.get())

        captured.reset()
        assertEquals(0, run("status"))
        assertTrue("쓰지 않는 토큰이 토큰 폴더에 남아 있습니다" in output)
        logout()
        captured.reset()
        assertEquals(0, run("status"))
        assertFalse("남아 있습니다" in output)
        assertEquals(0, login())
    }

    @Test
    fun `status points at tokens left by a failed logout`() {
        login()
        captured.reset()
        run("status")
        assertFalse("남아 있습니다" in output)
        store.disconnect(store.find()!!.connectionId, RemoteRevocation.CONFIRMED)
        run("status")
        assertTrue("남아 있습니다" in output)
    }

    @Test
    fun `login warns when the folder does not hold the connection`(log: CapturedOutput) {
        store.connect(UUID.randomUUID(), owner.userId)
        assertEquals(0, login { start ->
            assertTrue("이 토큰 폴더에 토큰이 없습니다" in log.all, "브라우저를 열기 전에 알린다")
            signIn(start)
        })
        assertEquals(tokens!!.connectionId, store.find()!!.connectionId)
    }

    @Test
    fun `login after a broken connection says the old one may remain`(log: CapturedOutput) {
        val connectionId = connect()
        file.locked(WAIT) { file.clearTokens() }
        store.requireRelogin(connectionId)
        assertEquals(0, login())
        assertTrue("앞 연결이 원격에 남아 있을 수 있습니다" in log.all)
        assertFalse("이 토큰 폴더에 토큰이 없습니다" in log.all)
    }

    @Test
    fun `damaged file does not block a new login`() {
        connect()
        Files.writeString(dir.resolve("credentials.json"), """{"tokens":"canary""")
        assertEquals(0, login())
        assertNotNull(tokens)
    }

    @Test
    fun `login finished elsewhere is kept and the new one is revoked`() {
        val exit = login { start ->
            val connectionId = UUID.randomUUID()
            val other = StoredTokens(connectionId, IssuedTokens("other", "other-refresh", clock.now, clock.now.plusSeconds(3600)))
            file.locked(WAIT) { file.write(Credentials("host", "client", other)) }
            store.connect(connectionId, owner.userId)
            signIn(start)
        }
        assertEquals(1, exit)
        assertEquals("other", tokens!!.issued.access)
        assertEquals("other-refresh", tokens!!.issued.refresh)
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
        assertTrue("ID 토큰 검증에 실패했습니다" in output)
        assertNotConnected()
        assertRevoked()
    }

    @Test
    fun `ES256 id token is accepted`() {
        server.idToken = { FakeAuthServer.signed("ES256", it) }
        assertEquals(0, login())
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

    /** 토큰이 발급됐어도 값을 몰라 해지할 수 없다. */
    @ParameterizedTest
    @ValueSource(strings = ["lost", "unreadable"])
    fun `lost exchange response points at the remote settings`(case: String) {
        server.onExchange = { exchange, _ -> if (case == "lost") exchange.close() else exchange.reply(200, "canary") }
        assertEquals(1, login())
        assertTrue("ChatGPT 설정에서 이 앱의 연결을 확인하세요" in output)
        assertNotConnected()
        assertEquals(1, server.tokenRequests.size)
        assertTrue(server.revokeRequests.isEmpty())
    }

    @Test
    fun `refused exchange does not point at the remote settings`() {
        server.onExchange = { exchange, _ ->
            exchange.reply(
                400,
                """{"error":"invalid_grant","access_token":"$tokenMarker","account_id":"$accountMarker",
                    "error_description":"$conversationMarker"}""",
            )
        }
        val diagnostics = captureChatGptOutput { assertEquals(1, login()) }
        assertRedacted(diagnostics)
        assertTrue("invalid_grant" in output && "ChatGPT 설정" !in output)
        assertEquals(1, server.tokenRequests.size)
        assertNotConnected()
    }

    /** 게이트웨이가 답을 잃고 대신 낸 오류일 수 있다. */
    @Test
    fun `server error on the exchange may have issued the token`() {
        server.onExchange = { exchange, _ -> exchange.reply(502, """{"error":"bad_gateway"}""") }
        assertEquals(1, login())
        assertTrue("status_502" in output && "ChatGPT 설정에서 이 앱의 연결을 확인하세요" in output)
        assertNotConnected()
        assertEquals(1, server.tokenRequests.size)
        assertTrue(server.revokeRequests.isEmpty())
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
        assertTrue(if (failing == "revoke") "해지를 확인하지 못했습니다" in output else "해지했습니다" in output)
    }

    @Test
    fun `start address opens once`() {
        val statuses = mutableListOf<Int>()
        val exit = login { start ->
            val authorize = redirect(start)
            fetch(start).let {
                statuses += it.statusCode()
                assertTrue("중단하고 다시 실행하세요" in it.body())
                assertTrue(it.headers().firstValue("Location").isEmpty)
            }
            fetch(redirect(authorize))
        }
        assertEquals(listOf(404), statuses)
        assertEquals(0, exit)
        assertTrue("직접 열지 않았는데 열리지 않으면 Ctrl+C 로 중단하고" in output)
    }

    @Test
    fun `korean output survives an ascii console`() {
        fun printed(charset: Charset): ByteArray {
            val bytes = ByteArrayOutputStream()
            PrintStream(bytes, true, charset).forKorean().println("연결")
            return bytes.toByteArray()
        }
        assertEquals("연결", printed(Charsets.US_ASCII).decodeToString().trim())
        assertEquals("연결", printed(Charsets.UTF_8).decodeToString().trim())
        // Windows 콘솔의 인코딩은 그대로 쓴다
        val korean = Charset.forName("MS949")
        assertEquals("연결", printed(korean).toString(korean).trim())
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
        assertEquals(0, exit)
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
            assertTrue("${busy.localPort} 포트를 열 수 없습니다" in output)
            assertTrue(server.authorizeRequests.isEmpty())
        }
        val free = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        assertEquals(0, run("login", "--login-id", admin.loginId, "--port", "$free"))
        assertEquals("http://127.0.0.1:$free/auth/callback", server.authorizeRequests.single()["redirect_uri"])
    }

    @Test
    fun `busy default port falls back to a free one`() {
        // 다른 프로그램이 이미 쓰고 있으면 열리지 않지만 결과는 같다
        val busy = runCatching { ServerSocket(1455, 1, LOOPBACK) }.getOrNull()
        try {
            assertEquals(0, login())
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
        assertTrue("DB 를 읽거나 쓰지 못했습니다" in output)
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
        context.beanFactory.registerSingleton("operator", ChatGptOperator(users, store, file, clock))
        val connections = ChatGptConnections(store, file, client, RecentMfa(users), LockedSessions(users, users), audit, transactions, clock)
        context.beanFactory.registerSingleton("connections", connections)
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

/**
 * 기본 CapturedOutput은 원래 콘솔에도 쓴다. 오류 응답을 다루는 동안에는 Gradle 보고서로
 * 전달하지 않고 두 스트림을 메모리에서 검사한다. 테스트가 실패해도 원래 캡처를 복구한다.
 */
internal fun captureChatGptOutput(action: () -> Unit): String {
    val stdout = System.out
    val stderr = System.err
    val buffer = ByteArrayOutputStream()
    PrintStream(buffer, true, Charsets.UTF_8).use { sink ->
        try {
            System.setOut(sink)
            System.setErr(sink)
            action()
        } finally {
            System.setOut(stdout)
            System.setErr(stderr)
        }
    }
    val text = buffer.toString(Charsets.UTF_8)
    assertFalse("canary" in text, "가짜 인증 정보 또는 대화 내용 노출")
    return text
}
