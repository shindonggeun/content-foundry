package foundry

import foundry.adapter.security.BcryptPasswordHasher
import foundry.application.auth.AttemptThrottle
import foundry.application.auth.AuthService
import foundry.application.auth.AuthSettings
import foundry.application.auth.ClientInfo
import foundry.support.FakeAuditStore
import foundry.support.FakeAuthStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration

class SessionTokenTest {
    private val passwords = BcryptPasswordHasher()
    private val store = FakeAuthStore()
    private val auth = AuthService(
        store, store, passwords, AttemptThrottle(store), FakeAuditStore(), TransactionOperations.withoutTransaction(),
        AuthSettings(Duration.ofHours(12), mfaRequired = false, "Content Foundry", Duration.ofMinutes(10)),
    )
    private val client = ClientInfo("192.0.2.1", userAgent = null)
    private val user = store.addUser(passwords)

    @Test
    fun `stored hash reveals neither the token nor the csrf token`() {
        val opened = auth.login(user.loginId, user.password, client)
        val stored = store.tokenHashes.single()
        assertEquals(3, setOf(opened.token, stored, opened.session.csrfToken).size)
        assertNull(auth.findSession(stored), "DB 의 값으로는 로그인할 수 없다")
        assertTrue(opened.token.matches(Regex("[A-Za-z0-9_-]{43}")), "32바이트")
    }

    @Test
    fun `csrf token is stable within a session and changes with it`() {
        val (first, second) = List(2) { auth.login(user.loginId, user.password, client) }
        repeat(2) { assertEquals(first.session.csrfToken, auth.findSession(first.token)?.csrfToken) }
        assertNotEquals(first.token, second.token)
        assertNotEquals(first.session.csrfToken, second.session.csrfToken)
    }
}
