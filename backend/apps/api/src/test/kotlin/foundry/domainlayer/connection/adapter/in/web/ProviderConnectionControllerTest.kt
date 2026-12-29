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
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 네 경로의 권한과 응답 모양. 저장과 감사의 SQL 은 `ProviderConnectionPostgresTest` 가 본다. */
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
    }

    @ParameterizedTest
    @CsvSource("GET, ''", "DELETE, ''", "PUT, /scheduled-use-consent", "DELETE, /scheduled-use-consent")
    fun `every path is for admins with a session and a csrf token`(method: String, suffix: String) {
        connect()
        val before = server.requests.get()
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, method, PATH + suffix))
        val member = users.addUser(passwords).openSession(port)
        assertError(403, "CHANNEL_ACCESS_DENIED", request(port, method, PATH + suffix, *member.headers))
        if (method != "GET") {
            val session = admin.openSession(port)
            assertError(403, "CSRF_TOKEN_INVALID", request(port, method, PATH + suffix, "Cookie", session.cookie))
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
    fun `old or missing second factor stops everything but looking and turning off`() {
        connect()
        val before = server.requests.get()
        val plain = admin.openSession(port)
        listOf("" to "DELETE", CONSENT to "PUT").forEach { (path, method) ->
            assertError(403, "RECENT_MFA_REQUIRED", call(plain, method, path))
        }

        val (session, secret) = admin.verifiedSession()
        state(call(session, "PUT", CONSENT))
        users.now += Duration.ofMinutes(10)
        listOf("" to "DELETE", CONSENT to "PUT").forEach { (path, method) ->
            assertError(403, "RECENT_MFA_REQUIRED", call(session, method, path))
        }
        assertEquals(before, server.requests.get())
        assertEquals("CONNECTED", state(call(session, "GET"))["status"].asString())
        assertTrue(state(call(session, "DELETE", CONSENT))["scheduledUseConsentedAt"].isNull)

        val again = session.after(verifyMfa(port, session, totpCode(secret, users.now)))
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

    private fun state(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        assertFalse("canary" in response.body(), response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ProviderConnection"), body))
        assertEquals(FIELDS, body.propertyNames().toSet())
        return body
    }

    companion object {
        private const val PATH = "/api/v1/provider-connections/chatgpt"
        private const val CONSENT = "/scheduled-use-consent"
        private val FIELDS = setOf("status", "connectedAt", "lastRefreshedAt", "scheduledUseConsentedAt", "remoteRevocation")

        @JvmStatic
        @DynamicPropertySource
        fun mfaKey(registry: DynamicPropertyRegistry) {
            val key = randomMfaKey()
            registry.add("AUTH_MFA_ENCRYPTION_KEY") { key }
        }
    }
}
