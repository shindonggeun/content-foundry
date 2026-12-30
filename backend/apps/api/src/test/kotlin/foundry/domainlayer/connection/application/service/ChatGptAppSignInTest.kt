package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.application.service.LockedSessions
import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.MfaStatus
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.connection.adapter.out.chatgpt.Endpoints
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthSignIn
import foundry.domainlayer.connection.adapter.out.chatgpt.PastedOAuthSignIn
import foundry.domainlayer.connection.application.port.out.PastedSignIn
import foundry.domainlayer.connection.application.port.out.SignInAttempt
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionBlock
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.connection.domain.model.SignInFailedException
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.UnprocessableRequestException
import foundry.support.ChatGptFixture
import foundry.support.FakeAuthServer
import foundry.support.FakeAuthServer.Companion.redirect
import foundry.support.FakeAuthServer.Companion.signIn
import foundry.support.FakeAuthStore
import foundry.support.concurrently
import foundry.support.reply
import foundry.support.store
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.dao.DataAccessException
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit.SECONDS

/** 앱의 로그인을 가짜 인증 서버로 끝까지 한다. 브라우저가 멈춘 주소는 열지 않고 글자로만 넘긴다. */
class ChatGptAppSignInTest : ChatGptFixture() {
    private val app by lazy { app() }
    private val session = session(owner)

    @Test
    fun `first sign-in registers the app and stores the connection`() {
        val started = app.start(session)
        assertEquals(clock.now.plus(Duration.ofMinutes(5)), started.expiresAt)
        val state = app.complete(session, browse(started), "trace")
        assertEquals(ConnectionStatus.CONNECTED, state.status)

        // PKCE, 등록 이름, 콜백 주소, resource 는 가짜 서버가 교환할 때 로그인 요청과 대조한다
        val authorize = server.authorizeRequests.single()
        assertEquals("dynamic_agent_client", authorize["client_id"])
        assertEquals(listOf("Content Foundry", "code", "S256"), listOf("agent_name_hint", "response_type", "code_challenge_method").map { authorize[it] })
        assertEquals(REDIRECT_URI, authorize["redirect_uri"])
        val exchange = server.tokenRequests.single()
        assertEquals(listOf("authorization_code", REDIRECT_URI, server.endpoints.api), listOf("grant_type", "redirect_uri", "resource").map { exchange[it] })
        listOf("state", "nonce", "code_challenge").forEach { assertTrue(authorize.getValue(it).length >= 43, it) }

        val saved = file.read()!!
        assertEquals(listOf(FakeAuthServer.CLIENT_ID, authorize["ext_agent_host_id"]), listOf(saved.clientId, saved.hostId))
        val connection = store.find()!!
        assertEquals(listOf(saved.tokens!!.connectionId, owner.userId), listOf(connection.connectionId, connection.connectedBy))
        val event = audit.events.single()
        assertEquals(
            listOf(owner.userId, "PROVIDER_CONNECTED", connection.connectionId, "trace", emptyMap<String, String>()),
            listOf(event.actorId, event.action, event.entityId, event.traceId, event.details),
        )
        assertTrue(server.revokeRequests.isEmpty())
    }

    @Test
    fun `later sign-in reuses the registration`() {
        connect()
        val hostId = file.read()!!.hostId
        store.disconnect(store.find()!!.connectionId, RemoteRevocation.CONFIRMED)
        file.locked(WAIT) { file.clearTokens() }
        assertEquals(ConnectionStatus.CONNECTED, app.complete(session, browse(app.start(session)), "trace").status)

        val authorize = server.authorizeRequests.single()
        assertEquals(listOf(FakeAuthServer.CLIENT_ID, null, hostId), listOf("client_id", "agent_name_hint", "ext_agent_host_id").map { authorize[it] })
        assertEquals(hostId, file.read()!!.hostId)
    }

    @ParameterizedTest
    @ValueSource(strings = ["relogin", "interrupted refresh"])
    fun `leftover token is revoked once at the start`(case: String) {
        if (case == "relogin") store.requireRelogin(connect()) else connect(refreshStartedAt = clock.now)
        val started = app.start(session)
        assertEquals(listOf("refresh-canary-1"), revoked())
        assertNull(tokens)
        app.complete(session, browse(started), "trace")
        assertEquals(1, server.revokeRequests.size)
        assertEquals("access-canary-2", tokens!!.issued.access)
    }

    @ParameterizedTest
    @ValueSource(strings = ["connected", "other connection", "no row"])
    fun `sign-in does not start over other tokens`(case: String) {
        when (case) {
            "connected" -> connect()
            else -> file.store(UUID.randomUUID(), server, clock.now)
        }
        if (case == "other connection") store.connect(UUID.randomUUID(), owner.userId)
        val reason = refused("connection") { app.start(session) }.getValue("connection")
        assertTrue((if (case == "connected") "먼저 연결을 해제하세요" else "서버에서 확인해야") in reason, reason)
        assertEquals("access-canary-1", tokens!!.issued.access)
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `address of another place is refused and the sign-in goes on`() {
        val address = browse(app.start(session))
        val query = address.substringAfter('?')
        val state = server.authorizeRequests.single().getValue("state")
        val before = server.requests.get()
        listOf(
            "canary", "?$query", REDIRECT_URI, "$REDIRECT_URI#$query",
            "http://localhost:1455/auth/callback?$query",
            "http://127.0.0.1/auth/callback?$query",
            "http://127.0.0.1:1456/auth/callback?$query",
            "http://127.0.0.1:14550/auth/callback?$query",
            "http://127.0.0.1:1455@evil.test/auth/callback?$query",
            "http://127.0.0.1:1455.evil.test/auth/callback?$query",
            "http://127.0.0.1:1455/auth/callback/other?$query",
            "http://127.0.0.1:1455/other?$query",
            "https://127.0.0.1:1455/auth/callback?$query",
            "${server.base}/token?$query",
            "$REDIRECT_URI?code=canary",
            "$REDIRECT_URI?code=canary&state=",
            "$REDIRECT_URI?code=canary&state=${state.reversed()}",
            "$REDIRECT_URI?code=canary&state=$state&state=$state",
            "$REDIRECT_URI?code=canary&code=other&state=$state",
            "$REDIRECT_URI?code=%zz&state=$state",
        ).forEach { wrong ->
            refused("callbackUrl") { app.complete(session, wrong, "trace") }
        }
        assertEquals(before, server.requests.get(), "붙여넣은 주소로도, 인증 서버로도 요청하지 않는다")
        assertEquals(ConnectionStatus.CONNECTED, app.complete(session, " \n$address#canary\n ", "trace").status)
    }

    @Test
    fun `sign-in ends after five minutes`() {
        val inTime = browse(app.start(session))
        clock.advance(LIFETIME.minusMillis(1))
        assertEquals(ConnectionStatus.CONNECTED, app.complete(session, inTime, "trace").status)

        disconnect()
        val late = browse(app.start(session))
        val requests = server.requests.get()
        clock.advance(LIFETIME)
        refused("signIn") { app.complete(session, late, "trace") }
        assertEquals(requests, server.requests.get())

        // 다른 로그인이 시작하면 만료된 값을 메모리에서 지운다. 시계를 되돌려도 남아 있지 않다
        app.start(session(owner))
        clock.advance(LIFETIME.negated())
        refused("signIn") { app.complete(session, late, "trace") }
        assertEquals(1, server.tokenRequests.size)
    }

    @Test
    fun `address works once`() {
        val address = browse(app.start(session))
        app.complete(session, address, "trace")
        val connectionId = tokens!!.connectionId
        refused("signIn") { app.complete(session, address, "trace") }
        assertEquals(1, server.tokenRequests.size)
        assertEquals(connectionId, store.find()!!.connectionId)
        refused("signIn") { app.complete(session(owner), address, "trace") }
    }

    /** 하나만 교환을 보낸다. 나머지는 교환이 끝나기를 기다리지 않고 거절된다. */
    @Test
    fun `same address sent at once is exchanged once`() {
        // 여덟이 모두 살아 있는 시도를 읽은 뒤에야 끝낼 수 있게 한다
        val together = CyclicBarrier(8)
        val app = app { real ->
            PastedSignIn { saved ->
                val attempt = real.begin(saved)
                object : SignInAttempt by attempt {
                    override fun read(callbackUrl: String) = attempt.read(callbackUrl).also { together.await(5, SECONDS) }
                }
            }
        }
        val address = browse(app.start(session))
        val others = CountDownLatch(7)
        server.onExchange = { exchange, idToken ->
            if (others.await(5, SECONDS)) with(server) { exchange.replyTokens(idToken) } else exchange.close()
        }
        val states = concurrently(8) {
            try {
                app.complete(session, address, "trace").status
            } catch (e: UnprocessableRequestException) {
                others.countDown()
                e.reasons.keys
            }
        }
        assertEquals(mapOf(ConnectionStatus.CONNECTED to 1, setOf("signIn") to 7), states.groupingBy { it }.eachCount())
        assertEquals(1, server.tokenRequests.size)
        assertEquals(listOf("PROVIDER_CONNECTED"), audit.actions)
        assertTrue(server.revokeRequests.isEmpty())
    }

    @Test
    fun `only the session that started can finish`() {
        val address = browse(app.start(session))
        listOf(session(owner), session(Actor(UUID.randomUUID(), "other", admin = true))).forEach { other ->
            refused("signIn") { app.complete(other, address, "trace") }
            // 다른 세션이 시작한 로그인과도 섞이지 않는다
            app.start(other)
            refused("callbackUrl") { app.complete(other, address, "trace") }
        }
        assertTrue(server.tokenRequests.isEmpty())
        assertEquals(ConnectionStatus.CONNECTED, app.complete(session, address, "trace").status)
    }

    @Test
    fun `starting again replaces the earlier sign-in`() {
        val first = browse(app.start(session))
        val second = browse(app.start(session))
        refused("callbackUrl") { app.complete(session, first, "trace") }
        assertTrue(server.tokenRequests.isEmpty())
        assertEquals(ConnectionStatus.CONNECTED, app.complete(session, second, "trace").status)
    }

    @ParameterizedTest
    @ValueSource(strings = ["access_denied", "invalid_scope", "<canary>", "no code", "empty code", "no client_id", "dynamic client_id", "other client_id"])
    fun `unusable callback ends the sign-in before the exchange`(case: String, log: CapturedOutput) {
        if (case == "other client_id") {
            file.locked(WAIT) { file.write(Credentials("urn:uuid:host-canary", "oaiapp_canary_saved", tokens = null)) }
        }
        server.callback = { authorize ->
            buildMap {
                put("state", authorize.getValue("state"))
                if (case in setOf("access_denied", "invalid_scope", "<canary>")) {
                    put("error", case)
                    put("error_description", "canary")
                }
                if (case != "no code") put("code", if (case == "empty code") "" else FakeAuthServer.CODE)
                if (case != "no client_id") put("client_id", if (case == "dynamic client_id") "dynamic_agent_client" else FakeAuthServer.CLIENT_ID)
            }
        }
        val address = browse(app.start(session))
        val reason = refused("signIn") { app.complete(session, address, "trace") }.getValue("signIn")
        assertEquals(case == "access_denied", "거부했습니다" in reason, reason)
        // 원인은 정해진 모양의 코드만 로그에 남기고 응답에는 넣지 않는다
        assertFalse("invalid_scope" in reason, reason)
        assertEquals(case == "invalid_scope", "invalid_scope" in log.all, log.all)
        assertTrue(server.tokenRequests.isEmpty())
        assertEnded { app.complete(session, address, "trace") }
        assertNotConnected()
    }

    /** 결과를 모르면 원격을 확인하라고 알리고, 어느 경우에도 다시 보내지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = ["lost", "unreadable", "201", "302", "500", "503", "400", "429", "not sent"])
    fun `exchange is sent at most once`(case: String, log: CapturedOutput) {
        server.onExchange = { exchange, _ ->
            when (case) {
                "lost" -> exchange.close()
                "unreadable" -> exchange.reply(200, "canary")
                else -> exchange.reply(case.toInt(), """{"error":"invalid_grant","error_description":"canary"}""")
            }
        }
        val app = if (case == "not sent") app(endpoints(token = URI("${closedAddress()}/token"))) else app
        val address = browse(app.start(session))
        val unknown = case in setOf("lost", "unreadable", "201", "302", "500", "503")
        val paths = if (unknown) arrayOf("signIn", "remoteConnection") else arrayOf("signIn")
        val reasons = refused(*paths) { app.complete(session, address, "trace") }
        if (unknown) assertTrue("ChatGPT 설정" in reasons.getValue("remoteConnection"))
        // 화면이 먼저 끊겨도 로그로 알 수 있다
        assertTrue("ChatGPT 로그인을 마치지 못했습니다${paths.toList()}: " in log.all, log.all)
        assertEquals(case == "400" || case == "429", "invalid_grant" in log.all, log.all)
        assertEnded { app.complete(session, address, "trace") }
        assertEquals(if (case == "not sent") 0 else 1, server.tokenRequests.size)
        assertTrue(server.revokeRequests.isEmpty())
        assertNotConnected()
    }

    @ParameterizedTest
    @ValueSource(strings = ["nonce", "aud", "signature", "no id token", "no keys", "scope", "token type", "revoke"])
    fun `token that cannot be trusted is revoked`(broken: String) {
        when (broken) {
            "signature" -> server.idToken = { FakeAuthServer.signed("RS256", it).dropLast(8) + "AAAAAAAA" }
            "no id token" -> server.onExchange = { exchange, _ -> with(server) { exchange.replyTokens() } }
            "no keys" -> server.jwksStatus = 503
            "scope" -> server.scope = "openid profile"
            "token type" -> server.onExchange = { exchange, idToken -> with(server) { exchange.replyTokens(idToken) { it["token_type"] = "mac" } } }
            "revoke" -> server.claims = { it + ("nonce" to "other") }
            else -> server.claims = { it + (broken to "other") }
        }
        if (broken == "revoke") server.revokeStatus = 500
        val address = browse(app.start(session))
        refusedAfterIssue(revoked = broken != "revoke") { app.complete(session, address, "trace") }
        assertNotConnected()
    }

    @ParameterizedTest
    @ValueSource(strings = ["connect", "audit", "file", "revoke"])
    fun `sign-in that cannot be stored is revoked and deleted`(failing: String) {
        val target = if (failing != "file") file else object : TokenFile by file {
            override fun write(credentials: Credentials) {
                file.write(credentials)
                if (credentials.tokens != null) throw ConnectionException("디스크가 가득 찼습니다")
            }
        }
        val app = app(file = target)
        val address = browse(app.start(session))
        when (failing) {
            "audit" -> audit.failing = "PROVIDER_CONNECTED"
            "file" -> Unit
            else -> store.failing = "connect"
        }
        if (failing == "revoke") server.revokeStatus = 500
        refusedAfterIssue(revoked = failing != "revoke") { app.complete(session, address, "trace") }
        assertNull(tokens)
        assertEquals(emptyList<String>(), audit.actions)
        assertEquals(1, server.tokenRequests.size)
    }

    @Test
    fun `token is revoked when the file stays locked`() {
        var busy = false
        val target = object : TokenFile by file {
            override fun <T> locked(wait: Duration, action: () -> T): T =
                if (busy) throw ConnectionException("다른 작업이 토큰 파일을 쓰고 있습니다") else file.locked(wait, action)
        }
        val app = app(file = target)
        val address = browse(app.start(session))
        busy = true
        refusedAfterIssue(revoked = true) { app.complete(session, address, "trace") }
        assertNotConnected()
    }

    @Test
    fun `interrupted exchange points at the remote settings`() {
        val address = browse(app.start(session))
        val worker = Thread.currentThread()
        server.onExchange = { _, _ ->
            worker.interrupt()
            Thread.sleep(200)
        }
        refused("signIn", "remoteConnection") { app.complete(session, address, "trace") }
        assertTrue(Thread.interrupted(), "중단 표시를 남긴다")
        assertEnded { app.complete(session, address, "trace") }
        assertEquals(1, server.tokenRequests.size)
        assertNotConnected()
    }

    @Test
    fun `command that finishes first keeps its connection`() {
        val address = browse(app.start(session))
        commandLogin()
        val connectionId = store.find()!!.connectionId
        refused("connection") { app.complete(session, address, "trace") }
        assertEquals(listOf(connectionId, connectionId), listOf(tokens!!.connectionId, store.find()!!.connectionId))
        assertEquals(listOf("refresh-canary-2"), revoked())
        assertEquals(listOf("PROVIDER_CONNECTED"), audit.actions)
    }

    @Test
    fun `app that finishes first keeps its connection`() {
        val failure = assertThrows(SignInFailedException::class.java) {
            commandLogin { start ->
                app.complete(session, browse(app.start(session)), "trace")
                signIn(start)
            }
        }
        assertEquals(listOf(ConnectionBlock.CONNECTED, false), listOf(failure.block, failure.remoteUnconfirmed))
        assertEquals("refresh-canary-1", tokens!!.issued.refresh)
        assertEquals(tokens!!.connectionId, store.find()!!.connectionId)
        assertEquals(listOf("refresh-canary-2"), revoked())
        assertEquals(listOf("PROVIDER_CONNECTED"), audit.actions)
    }

    /** 둘 다 교환까지 간 뒤에 놓아준다. 누가 이기든 연결은 하나이고 진 쪽의 토큰은 해지된다. */
    @Test
    fun `command and app at once leave one connection`() {
        val address = browse(app.start(session))
        val both = CyclicBarrier(2)
        server.onExchange = { exchange, idToken ->
            both.await(10, SECONDS)
            with(server) { exchange.replyTokens(idToken) }
        }
        val outcomes = concurrently(2) { index ->
            try {
                if (index == 0) app.complete(session, address, "trace") else commandLogin()
                true
            } catch (e: UnprocessableRequestException) {
                assertEquals(setOf("connection"), e.reasons.keys)
                false
            } catch (e: SignInFailedException) {
                assertEquals(ConnectionBlock.CONNECTED, e.block)
                false
            }
        }
        assertEquals(listOf(false, true), outcomes.sorted())
        assertEquals(tokens!!.connectionId, store.find()!!.connectionId)
        val lost = setOf("refresh-canary-1", "refresh-canary-2") - tokens!!.issued.refresh
        assertEquals(lost.toList(), revoked())
        assertEquals(listOf("PROVIDER_CONNECTED"), audit.actions)
    }

    @Test
    fun `connection made and ended meanwhile does not stop the sign-in`() {
        val address = browse(app.start(session))
        connect()
        disconnect()
        assertEquals(ConnectionStatus.CONNECTED, app.complete(session, address, "trace").status)
        assertEquals(tokens!!.connectionId, store.find()!!.connectionId)
    }

    @Test
    fun `tokens of another place that appear meanwhile are kept`() {
        val address = browse(app.start(session))
        val other = UUID.randomUUID()
        file.store(other, server, clock.now)
        server.revokeStatus = 500
        refused("connection", "remoteConnection") { app.complete(session, address, "trace") }
        assertEquals(other, tokens!!.connectionId)
        assertEquals(listOf("refresh-canary-2"), revoked())
        assertNull(store.find())
    }

    @ParameterizedTest
    @ValueSource(strings = ["not found", "not reachable"])
    fun `sign-in does not start without the auth server`(case: String) {
        val discovery = if (case == "not found") URI("${server.base}/nothing") else URI("${closedAddress()}/discovery")
        refused("signIn") { app(endpoints(discovery = discovery)).start(session) }
        assertTrue(server.tokenRequests.isEmpty())
    }

    /** 서버의 문제라 화면에서 고칠 수 없다. */
    @Test
    fun `broken storage is not reported as a refusal`() {
        val busy = object : TokenFile by file {
            override fun <T> locked(wait: Duration, action: () -> T): T = throw ConnectionException("다른 작업이 토큰 파일을 쓰고 있습니다")
        }
        assertThrows(ConnectionException::class.java) { app(file = busy).start(session) }
        store.failing = "find"
        assertThrows(DataAccessException::class.java) { app.start(session) }
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `only an admin can start or finish`() {
        val address = browse(app.start(session))
        val requests = server.requests.get()
        // 시작한 뒤 권한을 잃어도 마칠 수 없다
        val member = Session(session.sessionId, owner.copy(admin = false), "hash", "csrf", clock.now, session.mfa)
        assertThrows(ActionNotAllowedException::class.java) { app.start(member) }
        assertThrows(ActionNotAllowedException::class.java) { app.complete(member, address, "trace") }
        assertEquals(requests, server.requests.get())
    }

    @Test
    fun `sign-in inside a transaction is a bug`() {
        val address = browse(app.start(session))
        val requests = server.requests.get()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        try {
            assertThrows(IllegalStateException::class.java) { app.start(session) }
            assertThrows(IllegalStateException::class.java) { app.complete(session, address, "trace") }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }
        assertEquals(requests, server.requests.get())
    }

    private fun app(
        endpoints: Endpoints = server.endpoints, file: TokenFile = this.file, wrap: (PastedSignIn) -> PastedSignIn = { it },
    ): ChatGptAppSignIn {
        val client = OAuthClient(server.endpoints, clock)
        val pasted = PastedOAuthSignIn(endpoints, OAuthClient(endpoints, clock))
        val authStore = FakeAuthStore()
        val state = ChatGptConnections(store, file, client, RecentMfa(authStore), LockedSessions(authStore, authStore), audit, TRANSACTIONS, clock)
        return ChatGptAppSignIn(store, file, client, audit, TRANSACTIONS, wrap(pasted), state, clock)
    }

    private fun commandLogin(browser: (URI) -> Unit = ::signIn) {
        val client = OAuthClient(server.endpoints, clock)
        ChatGptLogin(store, file, client, OAuthSignIn(server.endpoints, client, WAIT, Clock.systemUTC()), audit, TRANSACTIONS)
            .login(owner, port = null, "trace", browser)
    }

    private fun session(actor: Actor) =
        Session(UUID.randomUUID(), actor, "hash", "csrf", Instant.MAX, MfaStatus(enrolled = false, pending = false, verifiedAt = null))

    /** 로그인하고 브라우저 주소창에 남는 주소. */
    private fun browse(started: StartedSignIn): String = redirect(started.signInUri).toString()

    private fun endpoints(token: URI = server.endpoints.token, discovery: URI = server.endpoints.discovery) = server.endpoints.let {
        Endpoints(it.issuer, it.authorize, token, discovery, it.api, it.trusts)
    }

    /** 아무도 듣지 않는 주소. */
    private fun closedAddress() = "http://127.0.0.1:${ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }}"

    private fun disconnect() {
        store.disconnect(store.find()!!.connectionId, RemoteRevocation.CONFIRMED)
        file.locked(WAIT) { file.clearTokens() }
    }

    /** 이유가 [paths] 뿐인지 보고 돌려준다. 붙여넣은 값, 서버의 경로, 명령의 안내가 섞이면 안 된다. */
    private fun refused(vararg paths: String, call: () -> Any): Map<String, String> {
        val failure = assertThrows(UnprocessableRequestException::class.java) { call() }
        assertEquals(paths.toSet(), failure.reasons.keys)
        failure.reasons.values.forEach { reason ->
            listOf("canary", "127.0.0.1", "chatgpt logout", "CHATGPT_TOKEN_DIR", "$home").forEach { assertFalse(it in reason, reason) }
        }
        assertNoSecret(failure)
        return failure.reasons
    }

    /** 실패한 까닭이 아니라, 이미 끝난 로그인이라서 거절됐는지. */
    private fun assertEnded(call: () -> Any) =
        assertTrue("진행 중인 로그인이 없거나" in refused("signIn", call = call).getValue("signIn"))

    private fun refusedAfterIssue(revoked: Boolean, call: () -> Any) {
        refused(*if (revoked) arrayOf("signIn") else arrayOf("signIn", "remoteConnection"), call = call)
        assertEquals(listOf("refresh-canary-1"), revoked())
    }

    private fun revoked() = server.revokeRequests.map { it["token"] }

    private fun assertNotConnected() {
        assertNull(store.find())
        assertNull(tokens)
        assertEquals(emptyList<String>(), audit.actions)
    }

    private companion object {
        const val REDIRECT_URI = "http://127.0.0.1:1455/auth/callback"
        val LIFETIME: Duration = Duration.ofMinutes(5)
        val WAIT: Duration = Duration.ofSeconds(10)
        val TRANSACTIONS: TransactionOperations = TransactionOperations.withoutTransaction()
    }
}
