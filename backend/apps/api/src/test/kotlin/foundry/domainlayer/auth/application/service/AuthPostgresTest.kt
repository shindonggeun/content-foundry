package foundry.domainlayer.auth.application.service

import foundry.domainlayer.auth.application.port.out.ClientInfo
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.application.port.out.SessionStore
import foundry.domainlayer.auth.application.port.out.UserStore
import foundry.domainlayer.auth.domain.model.AuthSettings
import foundry.global.audit.AuditStore
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.after
import foundry.support.assertError
import foundry.support.count
import foundry.support.request
import foundry.support.startApi
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.getBean
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** P1-24: 만료, 로그아웃, 비활성 사용자의 세션은 바로 막히고 DB 에는 토큰이 없다. */
@PostgresApiTest
class AuthPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val context: ApplicationContext,
) {
    @Test
    fun `session lasts twelve hours from login`() {
        val user = jdbc.addUser(passwords)
        val session = user.openSession(port)
        assertEquals(200, session.status())
        val length = "SELECT expires_at = created_at + INTERVAL '12 hours' FROM user_sessions WHERE user_id = ?"
        assertEquals(true, jdbc.sql(length).param(user.id).query(Boolean::class.java).single())
    }

    @Test
    fun `expired session is refused`() {
        val user = jdbc.addUser(passwords)
        val session = user.openSession(port)
        val expire = "UPDATE user_sessions SET created_at = now() - INTERVAL '2 hours', expires_at = now() WHERE user_id = ?"
        assertEquals(1, jdbc.sql(expire).param(user.id).update())
        session.assertRefused()
    }

    @Test
    fun `logout ends only that session`() {
        val user = jdbc.addUser(passwords)
        val (first, second) = List(2) { user.openSession(port) }
        assertEquals(204, request(port, "POST", "/api/v1/auth/logout", *first.headers).statusCode())
        first.assertRefused()
        assertEquals(200, second.status())
        assertEquals(1, jdbc.count("user_sessions WHERE user_id = ? AND revoked_at IS NOT NULL", user.id))
    }

    @Test
    fun `disabled user is refused at once`() {
        val user = jdbc.addUser(passwords)
        val session = user.openSession(port)
        jdbc.sql("UPDATE users SET enabled = FALSE WHERE id = ?").param(user.id).update()
        session.assertRefused()
        assertError(401, "AUTHENTICATION_REQUIRED", user.login(port))
    }

    @Test
    fun `wrong password creates no session`() {
        val user = jdbc.addUser(passwords)
        assertError(401, "AUTHENTICATION_REQUIRED", user.login(port, password = "wrong"))
        assertEquals(0, jdbc.count("user_sessions WHERE user_id = ?", user.id))
    }

    @Test
    fun `database holds neither the token nor the csrf token`() {
        val user = jdbc.addUser(passwords)
        val session = user.openSession(port)
        val row = jdbc.sql("SELECT s::text FROM user_sessions s WHERE user_id = ?").param(user.id)
            .query(String::class.java).single()
        assertFalse(session.cookie.substringAfter('=') in row)
        assertFalse(session.csrfToken in row)
    }

    @Test
    fun `bootstrap admin is created once and never overwritten`() {
        val admin = TestUser.random()
        val other = TestUser.random()
        start(admin.loginId, admin.password) { auth ->
            assertTrue(auth.login(admin.loginId, admin.password, CLIENT).session.actor.admin)
        }
        val stored = "SELECT password_hash FROM users WHERE login_id = ?"
        val first = jdbc.sql(stored).param(admin.loginId).query(String::class.java).single()
        assertTrue(first.startsWith("{bcrypt}"))
        start(admin.loginId, other.password) { auth -> auth.login(admin.loginId, admin.password, CLIENT) }
        assertEquals(first, jdbc.sql(stored).param(admin.loginId).query(String::class.java).single())
    }

    @Test
    fun `password change rotates the active session id and records the change once`() {
        val user = jdbc.addUser(passwords)
        val (current, other) = List(2) { user.openSession(port) }
        val oldId = current.currentId()
        val proposed = UUID.randomUUID().toString()
        val expiry = current.sessionInfo().at("/expiresAt")
        val auth = context.getBean<AuthService>()
        val authenticatedBeforeRotation = checkNotNull(auth.findSession(current.cookie.substringAfter('=')))
        val response = user.changePassword(current, proposed)
        val replacement = current.after(response)

        assertThrows(SessionEndedException::class.java) { auth.logout(authenticatedBeforeRotation) }
        assertNotEquals(oldId, replacement.currentId())
        assertEquals(expiry, replacement.sessionInfo().at("/expiresAt"))
        current.assertRefused()
        other.assertRefused()
        assertEquals(1, jdbc.count("user_sessions WHERE user_id = ? AND revoked_at IS NOT NULL", user.id))
        val audit =
            """
            audit_log WHERE actor_id = ? AND channel_id IS NULL AND action = 'PASSWORD_CHANGED'
              AND entity_type = 'USER' AND entity_id = actor_id AND safe_details = '{}'::jsonb AND created_at <= now()
            """
        assertEquals(1, jdbc.count(audit, user.id))
        assertError(401, "AUTHENTICATION_REQUIRED", user.login(port))
        assertEquals(200, user.login(port, proposed).statusCode())
    }

    @Test
    fun `failed password change audit rolls back the new password and session changes`() {
        val user = jdbc.addUser(passwords)
        val (current, other) = List(2) { user.openSession(port) }
        val oldId = current.currentId()
        val proposed = UUID.randomUUID().toString()

        jdbc.whileFailing("INSERT", "audit_log", "NEW.actor_id = '${user.id}' AND NEW.action = 'PASSWORD_CHANGED'") {
            val failed = user.changePassword(current, proposed)
            assertError(500, "INTERNAL_ERROR", failed)
            assertEquals(emptyList<String>(), failed.headers().allValues("Set-Cookie"))
        }
        assertEquals(oldId, current.currentId())
        assertEquals(200, other.status())
        assertError(401, "AUTHENTICATION_REQUIRED", user.login(port, proposed))
        assertEquals(200, user.login(port).statusCode())
        assertEquals(0, jdbc.count("audit_log WHERE actor_id = ? AND action = 'PASSWORD_CHANGED'", user.id))
    }

    @Test
    fun `login already compared against the old password cannot open a session after the change`() {
        val user = jdbc.addUser(passwords)
        val session = user.openSession(port)
        val verified = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val pausingHasher = object : PasswordHasher by passwords {
            override fun matches(password: String, hash: String): Boolean = passwords.matches(password, hash).also {
                verified.countDown()
                check(resume.await(15, TimeUnit.SECONDS))
            }
        }
        val login = AuthService(
            context.getBean<UserStore>(), context.getBean<SessionStore>(), pausingHasher, context.getBean<AttemptThrottle>(),
            context.getBean<AuditStore>(), context.getBean<TransactionOperations>(), context.getBean<AuthSettings>(),
            context.getBean<RecentMfa>(),
        )
        val result = CompletableFuture.supplyAsync { runCatching { login.login(user.loginId, user.password, CLIENT) } }
        try {
            assertTrue(verified.await(10, TimeUnit.SECONDS))
            assertEquals(200, user.changePassword(session, UUID.randomUUID().toString()).statusCode())
        } finally {
            resume.countDown()
        }
        assertInstanceOf(LoginFailedException::class.java, result.get(10, TimeUnit.SECONDS).exceptionOrNull())
        assertEquals(1, jdbc.count("user_sessions WHERE user_id = ? AND revoked_at IS NULL", user.id))
    }

    private fun TestUser.changePassword(session: TestSession, proposed: String) =
        request(
            port, "PUT", "/api/v1/auth/password", *session.headers,
            body = Contracts.json.writeValueAsString(mapOf("currentPassword" to password, "newPassword" to proposed)),
        )

    private fun TestSession.sessionInfo() =
        Contracts.json.readTree(request(port, "GET", "/api/v1/auth/session", "Cookie", cookie).body())

    private fun TestSession.currentId() =
        Contracts.json.readTree(request(port, "GET", "/api/v1/auth/sessions", "Cookie", cookie).body())["items"].values()
            .single { it["current"].asBoolean() }["sessionId"].asString()

    private fun start(loginId: String, password: String, check: (AuthService) -> Unit) {
        startApi("BOOTSTRAP_ADMIN_LOGIN_ID=$loginId", "BOOTSTRAP_ADMIN_PASSWORD=$password") {
            check(it.getBean(AuthService::class.java))
        }
    }

    private fun TestSession.status() = request(port, "GET", "/api/v1/auth/session", "Cookie", cookie).statusCode()

    private fun TestSession.assertRefused() =
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", "Cookie", cookie))

    private companion object {
        val CLIENT = ClientInfo("192.0.2.1", userAgent = null)
    }
}
