package foundry

import foundry.application.auth.AuthService
import foundry.application.auth.PasswordHasher
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient

/** P1-24: 만료, 로그아웃, 비활성 사용자의 세션은 바로 막히고 DB 에는 토큰이 없다. */
@PostgresApiTest
class AuthPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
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
            assertTrue(auth.login(admin.loginId, admin.password).session.actor.admin)
        }
        val stored = "SELECT password_hash FROM users WHERE login_id = ?"
        val first = jdbc.sql(stored).param(admin.loginId).query(String::class.java).single()
        assertTrue(first.startsWith("{bcrypt}"))
        start(admin.loginId, other.password) { auth -> auth.login(admin.loginId, admin.password) }
        assertEquals(first, jdbc.sql(stored).param(admin.loginId).query(String::class.java).single())
    }

    private fun start(loginId: String, password: String, check: (AuthService) -> Unit) {
        val args = TestPostgres.settings + listOf(
            "spring.profiles.active=api,test",
            "server.port=0",
            "BOOTSTRAP_ADMIN_LOGIN_ID=$loginId",
            "BOOTSTRAP_ADMIN_PASSWORD=$password",
            "AUTH_COOKIE_SECURE=true",
        )
        SpringApplicationBuilder(ContentFoundryApplication::class.java)
            .run(*args.map { "--$it" }.toTypedArray())
            .use { check(it.getBean(AuthService::class.java)) }
    }

    private fun TestSession.status() = request(port, "GET", "/api/v1/auth/session", "Cookie", cookie).statusCode()

    private fun TestSession.assertRefused() =
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", "Cookie", cookie))
}
