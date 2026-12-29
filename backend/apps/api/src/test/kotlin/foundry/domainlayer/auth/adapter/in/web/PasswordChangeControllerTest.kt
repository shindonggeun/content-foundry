package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuditStore
import foundry.support.FakeAuthStore
import foundry.support.TestSession
import foundry.support.after
import foundry.support.assertError
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import java.util.UUID

@ApiServerTest
class PasswordChangeControllerTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val audit: FakeAuditStore,
    private val passwords: PasswordHasher,
) {
    @BeforeEach
    fun resetAttempts() = store.clearAttempts()

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `password change replaces the current cookie and revokes other sessions without exposing passwords`(output: CapturedOutput) {
        val user = store.addUser(passwords)
        val (current, other) = List(2) { user.openSession(port) }
        val stranger = store.addUser(passwords).openSession(port)
        val proposed = UUID.randomUUID().toString()
        val body = body(user.password, proposed)
        val invalid = send(Contracts.json.writeValueAsString(mapOf(proposed to user.password)), *current.headers)
        val changed = send(body, *current.headers)
        val replacement = current.after(changed)
        val info = Contracts.json.readTree(changed.body())

        assertError(400, "VALIDATION_FAILED", invalid, "", "/currentPassword", "/newPassword")
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("SessionInfo"), info))
        assertNotEquals(current.cookie, replacement.cookie)
        assertNotEquals(current.csrfToken, replacement.csrfToken)
        assertEquals(sessionInfo(replacement).body(), changed.body())
        assertTrue(changed.headers().firstValue("Set-Cookie").orElseThrow().endsWith("Secure; HttpOnly; SameSite=Lax"))
        for (ended in listOf(current, other)) assertError(401, "AUTHENTICATION_REQUIRED", sessionInfo(ended))
        assertEquals(200, sessionInfo(stranger).statusCode())
        assertError(
            403, "CSRF_TOKEN_INVALID",
            send(body, "Cookie", replacement.cookie, "X-CSRF-Token", current.csrfToken),
        )
        assertError(401, "AUTHENTICATION_REQUIRED", user.login(port))
        assertEquals(200, user.login(port, proposed).statusCode())

        val event = audit.eventsOf(user.id).single()
        assertEquals("PASSWORD_CHANGED", event.action)
        assertEquals("USER", event.entityType)
        assertEquals(user.id, event.entityId)
        assertEquals(emptyMap<String, String>(), event.details)
        assertFalse(listOf(user.password, proposed).any { it in changed.body() || it in invalid.body() || it in output.all })
    }

    @Test
    fun `password change validates authentication csrf and the password policy`() {
        val user = store.addUser(passwords)
        val session = user.openSession(port)
        val proposed = "가".repeat(24)
        assertError(401, "AUTHENTICATION_REQUIRED", send(body(user.password, proposed)))
        assertError(403, "CSRF_TOKEN_INVALID", send(body(user.password, proposed), "Cookie", session.cookie))
        assertError(400, "VALIDATION_FAILED", send(body("a".repeat(73), proposed), *session.headers), "/currentPassword")
        for (invalid in listOf("a".repeat(11), "가".repeat(25))) {
            assertError(400, "VALIDATION_FAILED", send(body(user.password, invalid), *session.headers), "/newPassword")
        }
        assertError(
            422, "UNPROCESSABLE_REQUEST", send(body(user.password, user.password), *session.headers), "/newPassword",
        )
        val changed = send(body(user.password, proposed), *session.headers)
        assertEquals(200, changed.statusCode())
        val replacement = session.after(changed)
        assertError(
            400, "VALIDATION_FAILED", send(body(proposed, "🔒".repeat(5)), *replacement.headers), "/newPassword",
        )
        assertEquals(200, send(body(proposed, "🔒".repeat(6)), *replacement.headers).statusCode())
    }

    @Test
    fun `incorrect current passwords and login share attempt limits`() {
        val user = store.addUser(passwords)
        val session = user.openSession(port)
        repeat(4) {
            val response = send(body("incorrect", "replacement-password"), *session.headers)
            assertError(422, "UNPROCESSABLE_REQUEST", response, "/currentPassword")
            assertEquals(emptyList<String>(), response.headers().allValues("Set-Cookie"))
        }
        assertError(401, "AUTHENTICATION_REQUIRED", user.login(port, "incorrect"))
        for (response in listOf(send(body(user.password, "replacement-password"), *session.headers), user.login(port))) {
            assertError(429, "TOO_MANY_ATTEMPTS", response)
            assertEquals("5", response.headers().firstValue("Retry-After").orElseThrow())
        }
        assertEquals(200, sessionInfo(session).statusCode())
        assertEquals(emptyList<String>(), audit.actionsOf(user))
    }

    private fun body(current: String, new: String) =
        Contracts.json.writeValueAsString(mapOf("currentPassword" to current, "newPassword" to new))

    private fun send(body: String, vararg headers: String) =
        request(port, "PUT", "/api/v1/auth/password", *headers, body = body)

    private fun sessionInfo(session: TestSession) =
        request(port, "GET", "/api/v1/auth/session", "Cookie", session.cookie)
}
