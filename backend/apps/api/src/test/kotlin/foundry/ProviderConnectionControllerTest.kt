package foundry

import foundry.adapter.chatgpt.CredentialFile
import foundry.application.auth.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.ChatGptTestBeans
import foundry.support.Contracts
import foundry.support.FakeAuthServer
import foundry.support.FakeAuthStore
import foundry.support.FakeConnectionStore
import foundry.support.RecordedAudit
import foundry.support.TestSession
import foundry.support.TestTokenDir
import foundry.support.TestUser
import foundry.support.assertError
import foundry.support.request
import foundry.support.store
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
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Instant
import java.util.UUID

/** 네 경로의 권한과 응답 모양. 저장과 감사의 SQL 은 [ProviderConnectionPostgresTest] 가 본다. */
@ApiServerTest
@Import(ChatGptTestBeans::class, ProviderConnectionControllerTest.Stores::class)
@ExtendWith(OutputCaptureExtension::class)
class ProviderConnectionControllerTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val users: FakeAuthStore,
    private val passwords: PasswordHasher,
    private val server: FakeAuthServer,
    private val file: CredentialFile,
    private val dir: TestTokenDir,
    private val store: FakeConnectionStore,
    private val audit: RecordedAudit,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class Stores {
        @Bean
        @Primary
        fun fakeConnectionStore() = FakeConnectionStore()

        @Bean
        @Primary
        fun recordedAudit() = RecordedAudit()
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
        assertEquals(emptyList<String>(), audit.actions)
    }

    @Test
    fun `connection is shown, consented and disconnected without secrets`() {
        val session = admin.openSession(port)
        val empty = state(call(session, "GET"))
        assertEquals("DISCONNECTED", empty["status"].asString())
        assertTrue((FIELDS - "status").all { empty[it].isNull })

        val connectionId = connect()
        val connected = state(call(session, "GET"))
        assertEquals("CONNECTED", connected["status"].asString())
        assertTrue(connected["scheduledUseConsentedAt"].isNull)

        val consented = state(call(session, "PUT", CONSENT))["scheduledUseConsentedAt"].asString()
        assertEquals(consented, state(call(session, "PUT", CONSENT))["scheduledUseConsentedAt"].asString())
        val other = users.addUser(passwords, admin = true).openSession(port)
        assertError(403, "CHANNEL_ACCESS_DENIED", call(other, "PUT", CONSENT))
        assertTrue(state(call(other, "DELETE", CONSENT))["scheduledUseConsentedAt"].isNull)

        val gone = state(call(other, "DELETE"))
        assertEquals(listOf("DISCONNECTED", "CONFIRMED"), listOf("status", "remoteRevocation").map { gone[it].asString() })
        assertNull(file.read()!!.tokens)
        assertEquals(gone, state(call(session, "DELETE")))
        assertError(422, "UNPROCESSABLE_REQUEST", call(session, "PUT", CONSENT), "/connection")
        assertEquals(
            listOf("SCHEDULED_USE_CONSENTED", "SCHEDULED_USE_CONSENT_WITHDRAWN", "PROVIDER_DISCONNECTED"), audit.actions,
        )
        assertEquals(setOf(connectionId), audit.events.map { it.entityId }.toSet())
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

    private fun call(session: TestSession, method: String, suffix: String = "") = request(port, method, PATH + suffix, *session.headers)

    private fun state(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        assertFalse("canary" in response.body(), response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ProviderConnection"), body))
        assertEquals(FIELDS, body.propertyNames().toSet())
        return body
    }

    private companion object {
        const val PATH = "/api/v1/provider-connections/chatgpt"
        const val CONSENT = "/scheduled-use-consent"
        val FIELDS = setOf("status", "connectedAt", "lastRefreshedAt", "scheduledUseConsentedAt", "remoteRevocation")
    }
}
