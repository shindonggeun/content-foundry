package foundry.domainlayer.connection.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuditStore
import foundry.support.FakeAuthServer
import foundry.support.FakeAuthStore
import foundry.support.FakeConnectionStore
import foundry.support.TestSession
import foundry.support.TestTokenDir
import foundry.support.TestUser
import foundry.support.after
import foundry.support.assertError
import foundry.support.confirmTotp
import foundry.support.randomMfaKey
import foundry.support.reply
import foundry.support.request
import foundry.support.startTotp
import foundry.support.store
import foundry.support.totpCode
import foundry.support.verifyMfa
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 여섯 경로의 권한과 응답 모양. 로그인의 갈래는 `ChatGptAppSignInTest` 가, 저장과 감사의 SQL 은 `ProviderConnectionPostgresTest` 가 본다. */
@ApiServerTest
@Import(ProviderConnectionControllerTest.Stores::class)
@ExtendWith(OutputCaptureExtension::class)
class ProviderConnectionControllerTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val users: FakeAuthStore,
    private val passwords: PasswordHasher,
    private val server: FakeAuthServer,
    private val file: CredentialFile,
    private val dir: TestTokenDir,
    private val store: FakeConnectionStore,
    private val audit: FakeAuditStore,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class Stores {
        @Bean
        @Primary
        fun fakeConnectionStore() = FakeConnectionStore()
    }

    private val admin: TestUser = users.addUser(passwords, admin = true)

    @AfterEach
    fun reset(output: CapturedOutput) {
        assertFalse("canary" in output.all, output.all)
        store.clear()
        audit.events.clear()
        file.locked(Duration.ofSeconds(5)) { file.clearTokens() }
    }

    @ParameterizedTest
    @CsvSource(
        "GET, ''", "DELETE, ''", "PUT, /scheduled-use-consent", "DELETE, /scheduled-use-consent",
        "POST, /sign-in", "POST, /sign-in/complete",
    )
    fun `every path is for admins with a session and a csrf token`(method: String, suffix: String) {
        connect()
        val before = server.requests.get()
        val body = callbackBody("canary").takeIf { suffix == COMPLETE }
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, method, PATH + suffix, body = body))
        val member = users.addUser(passwords).openSession(port)
        assertError(403, "CHANNEL_ACCESS_DENIED", request(port, method, PATH + suffix, *member.headers, body = body))
        if (method != "GET") {
            val session = admin.openSession(port)
            assertError(403, "CSRF_TOKEN_INVALID", request(port, method, PATH + suffix, "Cookie", session.cookie, body = body))
        }
        assertEquals(before, server.requests.get())
        assertEquals("CONNECTED", state(call(admin.openSession(port), "GET"))["status"].asString())
        assertEquals(emptyList<String>(), connectionEvents().map { it.action })
    }

    @Test
    fun `connection is shown, consented and disconnected without secrets`() {
        val (session) = admin.verifiedSession()
        val empty = state(call(session, "GET"))
        assertEquals("DISCONNECTED", empty["status"].asString())
        assertTrue((FIELDS - "status").all { empty[it].isNull })

        val connectionId = connect()
        val connected = state(call(session, "GET"))
        assertEquals("CONNECTED", connected["status"].asString())
        assertTrue(connected["scheduledUseConsentedAt"].isNull)

        val consented = state(call(session, "PUT", CONSENT))["scheduledUseConsentedAt"].asString()
        assertEquals(consented, state(call(session, "PUT", CONSENT))["scheduledUseConsentedAt"].asString())
        val other = users.addUser(passwords, admin = true).verifiedSession().first
        assertError(403, "CHANNEL_ACCESS_DENIED", call(other, "PUT", CONSENT))
        assertTrue(state(call(other, "DELETE", CONSENT))["scheduledUseConsentedAt"].isNull)

        val gone = state(call(other, "DELETE"))
        assertEquals(listOf("DISCONNECTED", "CONFIRMED"), listOf("status", "remoteRevocation").map { gone[it].asString() })
        assertNull(file.read()!!.tokens)
        assertEquals(gone, state(call(session, "DELETE")))
        assertError(422, "UNPROCESSABLE_REQUEST", call(session, "PUT", CONSENT), "/connection")
        assertEquals(
            listOf("SCHEDULED_USE_CONSENTED", "SCHEDULED_USE_CONSENT_WITHDRAWN", "PROVIDER_DISCONNECTED"),
            connectionEvents().map { it.action },
        )
        assertEquals(setOf(connectionId), connectionEvents().map { it.entityId }.toSet())
    }

    @Test
    fun `an unenrolled admin can connect and consent but cannot disconnect`() {
        val session = admin.openSession(port)
        val address = browse(start(session))
        assertError(422, "UNPROCESSABLE_REQUEST", complete(session, "$address&state=canary").alsoClean(), "/callbackUrl")
        val connected = state(complete(session, address))
        assertEquals("CONNECTED", connected["status"].asString())
        assertTrue((FIELDS - "status" - "connectedAt").all { connected[it].isNull })
        assertEquals(connected, state(call(session, "GET")))
        assertEquals(listOf("PROVIDER_CONNECTED" to admin.id), connectionEvents().map { it.action to it.actorId })
        assertEquals(store.find()!!.connectionId, file.read()!!.tokens!!.connectionId)

        assertError(403, "RECENT_MFA_REQUIRED", call(session, "DELETE"))
        val consentedAt = state(call(session, "PUT", CONSENT))["scheduledUseConsentedAt"]
        assertFalse(consentedAt.isNull)
        assertEquals(consentedAt, state(call(session, "PUT", CONSENT))["scheduledUseConsentedAt"])
        repeat(2) { assertTrue(state(call(session, "DELETE", CONSENT))["scheduledUseConsentedAt"].isNull) }
        assertEquals(
            listOf("PROVIDER_CONNECTED", "SCHEDULED_USE_CONSENTED", "SCHEDULED_USE_CONSENT_WITHDRAWN"),
            connectionEvents().map { it.action },
        )
        assertError(422, "UNPROCESSABLE_REQUEST", complete(session, address).alsoClean(), "/signIn")
        assertError(422, "UNPROCESSABLE_REQUEST", call(session, "POST", SIGN_IN).alsoClean(), "/connection")
        assertEquals("CONNECTED", state(call(session, "GET"))["status"].asString())
    }

    /** 등록한 뒤에는 로그인 주소에 `client_id` 가 들어 있다. 실패한 까닭과 다음에 할 일만 답한다. */
    @Test
    fun `failed sign-in tells what to check without the pasted values`() {
        connect()
        store.clear()
        file.locked(Duration.ofSeconds(5)) { file.clearTokens() }
        val session = admin.openSession(port)
        val started = start(session)
        assertTrue(FakeAuthServer.CLIENT_ID in started["signInUrl"].asString())
        server.onExchange = { exchange, _ -> exchange.reply(503, "canary") }
        try {
            val failed = complete(session, browse(started)).alsoClean()
            assertError(422, "UNPROCESSABLE_REQUEST", failed, "/signIn", "/remoteConnection")
        } finally {
            server.onExchange = { exchange, idToken -> with(server) { exchange.replyTokens(idToken) } }
        }
        assertEquals("DISCONNECTED", state(call(session, "GET"))["status"].asString())
        assertEquals(emptyList<String>(), connectionEvents().map { it.action })
    }

    @Test
    fun `malformed body is refused before the admin check and not repeated`() {
        val session = admin.openSession(port)
        val address = browse(start(session))
        val before = server.requests.get()
        val pasted = Contracts.json.writeValueAsString(address)
        mapOf(
            pasted to "",
            "canary" to "",
            "{}" to "/callbackUrl",
            """{"callbackUrl":null}""" to "/callbackUrl",
            """{"callbackUrl":""}""" to "/callbackUrl",
            """{"callbackUrl":[$pasted]}""" to "/callbackUrl",
            callbackBody("canary".padEnd(4097, 'x')) to "/callbackUrl",
            """{"callbackUrl":$pasted,"code":"canary"}""" to "",
            // 주소를 이름 자리에 넣어도 되돌려주지 않는다
            """{"callbackUrl":$pasted,$pasted:1}""" to "",
        ).forEach { (body, path) ->
            assertError(400, "VALIDATION_FAILED", request(port, "POST", PATH + COMPLETE, *session.headers, body = body).alsoClean(), path)
        }
        val form = request(
            port, "POST", PATH + COMPLETE, *session.headers, body = callbackBody(address), contentType = "text/plain",
        )
        assertError(400, "VALIDATION_FAILED", form.alsoClean())
        // 관리자가 아니어도 형식을 먼저 본다
        val member = users.addUser(passwords).openSession(port)
        assertError(400, "VALIDATION_FAILED", request(port, "POST", PATH + COMPLETE, *member.headers, body = "{}"), "/callbackUrl")
        assertEquals(before, server.requests.get())
        // 틀린 본문은 시도를 쓰지 않는다
        assertEquals("CONNECTED", state(complete(session, address))["status"].asString())
    }

    @Test
    fun `enrolled owner needs recent verification to consent but can withdraw with a stale verification`() {
        connect()
        val before = server.requests.get()
        val (session, secret) = admin.verifiedSession()
        val pending = admin.openSession(port)
        assertError(401, "MFA_REQUIRED", call(pending, "PUT", CONSENT))
        assertFalse(state(call(session, "PUT", CONSENT))["scheduledUseConsentedAt"].isNull)
        users.now += Duration.ofMinutes(10)
        listOf("" to "DELETE", CONSENT to "PUT").forEach { (path, method) ->
            assertError(403, "RECENT_MFA_REQUIRED", call(session, method, path))
        }
        assertEquals(before, server.requests.get())
        assertEquals("CONNECTED", state(call(session, "GET"))["status"].asString())
        assertTrue(state(call(session, "DELETE", CONSENT))["scheduledUseConsentedAt"].isNull)

        val again = session.after(verifyMfa(port, session, totpCode(secret, users.now)))
        assertFalse(state(call(again, "PUT", CONSENT))["scheduledUseConsentedAt"].isNull)
        assertEquals("DISCONNECTED", state(call(again, "DELETE"))["status"].asString())
    }

    @Test
    fun `unreadable token file is a server error without details`() {
        connect()
        val path = dir.path.resolve("credentials.json")
        val saved = Files.readAllBytes(path)
        Files.delete(path)
        Files.createDirectory(path)
        try {
            assertError(500, "INTERNAL_ERROR", call(admin.openSession(port), "GET"))
        } finally {
            Files.delete(path)
            Files.write(path, saved)
        }
    }

    private fun connect(): UUID = UUID.randomUUID().also {
        file.store(it, server, Instant.now().plusSeconds(3600))
        store.connect(it, admin.id)
    }

    /** TOTP 를 켜고 방금 확인한 세션과 그 비밀값. */
    private fun TestUser.verifiedSession(): Pair<TestSession, String> {
        val session = openSession(port)
        val secret = startTotp(port, session)
        return session.after(confirmTotp(port, session, totpCode(secret, users.now)), "/session") to secret
    }

    private fun connectionEvents() = audit.events.filter { it.entityType == "PROVIDER_CONNECTION" }

    private fun call(session: TestSession, method: String, suffix: String = "") = request(port, method, PATH + suffix, *session.headers)

    /** 로그인을 시작한 응답. 이 응답에만 `client_id` 가 있을 수 있다. */
    private fun start(session: TestSession): JsonNode {
        val response = call(session, "POST", SIGN_IN)
        assertEquals(200, response.statusCode(), response.body())
        assertTrue("no-store" in response.headers().firstValue("Cache-Control").orElse(""))
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ChatGptSignIn"), body))
        val left = Duration.between(Instant.now(), Instant.parse(body["expiresAt"].asString()))
        assertTrue(left > Duration.ofMinutes(4) && left <= Duration.ofMinutes(5), "$left")
        return body
    }

    /** 로그인하고 브라우저 주소창에 남는 주소. 콜백은 열지 않는다. */
    private fun browse(started: JsonNode) = FakeAuthServer.redirect(URI(started["signInUrl"].asString())).toString()

    private fun complete(session: TestSession, callbackUrl: String) =
        request(port, "POST", PATH + COMPLETE, *session.headers, body = callbackBody(callbackUrl))

    private fun callbackBody(callbackUrl: String): String = Contracts.json.writeValueAsString(mapOf("callbackUrl" to callbackUrl))

    /** 보낸 주소와 그 안의 값을 되돌려주지 않았는지 본다. */
    private fun HttpResponse<String>.alsoClean() = also { response ->
        listOf("canary", "127.0.0.1", "state=").forEach { assertFalse(it in response.body(), response.body()) }
        assertTrue("no-store" in response.headers().firstValue("Cache-Control").orElse(""))
    }

    private fun state(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        response.alsoClean()
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ProviderConnection"), body))
        assertEquals(FIELDS, body.propertyNames().toSet())
        return body
    }

    companion object {
        private const val PATH = "/api/v1/provider-connections/chatgpt"
        private const val CONSENT = "/scheduled-use-consent"
        private const val SIGN_IN = "/sign-in"
        private const val COMPLETE = "$SIGN_IN/complete"
        private val FIELDS = setOf("status", "connectedAt", "lastRefreshedAt", "scheduledUseConsentedAt", "remoteRevocation")

        @JvmStatic
        @DynamicPropertySource
        fun mfaKey(registry: DynamicPropertyRegistry) {
            val key = randomMfaKey()
            registry.add("AUTH_MFA_ENCRYPTION_KEY") { key }
        }
    }
}
