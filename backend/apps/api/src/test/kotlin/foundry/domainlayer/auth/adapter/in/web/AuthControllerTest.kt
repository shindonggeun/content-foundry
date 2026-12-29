package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.TestUser
import foundry.support.assertError
import foundry.support.errorWithoutTraceId
import foundry.support.postAuth
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort

/** 로그인, 로그아웃, 세션 조회의 모양. 만료와 폐기는 [AuthPostgresTest] 가 본다. */
@ApiServerTest
class AuthControllerTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    @Test
    fun `login sets a protected cookie and returns the session`() {
        val user = store.addUser(passwords, admin = true)
        val response = user.login(port)
        assertEquals(200, response.statusCode())

        val cookie = response.headers().allValues("Set-Cookie").single()
        val attributes = cookie.split("; ").drop(1).filterNot { it.startsWith("Expires=") }.toSet()
        assertEquals(setOf("Path=/", "Max-Age=43200", "Secure", "HttpOnly", "SameSite=Lax"), attributes)

        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("SessionInfo"), body))
        assertEquals(user.id.toString(), body.at("/user/userId").asString())
        assertEquals(true, body.at("/user/admin").asBoolean())
        val token = cookie.substringAfter("cf_session=").substringBefore(';')
        assertFalse(token in response.body(), "세션 토큰은 쿠키로만 나간다")
        assertFalse(store.tokenHashes.any { it in response.body() })
    }

    @Test
    fun `login id is not case sensitive`() {
        val user = store.addUser(passwords)
        assertEquals(200, TestUser(user.id, user.loginId.uppercase(), user.password).login(port).statusCode())
    }

    @Test
    fun `every login failure looks the same`() {
        val responses = listOf(
            TestUser.random().login(port),
            store.addUser(passwords).login(port, password = "wrong"),
            store.addUser(passwords, enabled = false).login(port),
        )
        responses.forEach {
            assertError(401, "AUTHENTICATION_REQUIRED", it)
            assertEquals("Session", it.headers().firstValue("WWW-Authenticate").orElse(null))
            assertEquals(emptyList<String>(), it.headers().allValues("Set-Cookie"))
        }
        assertEquals(1, responses.map(::errorWithoutTraceId).toSet().size)
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `login failure is logged without the input`(output: CapturedOutput) {
        val user = TestUser.random()
        user.login(port)
        assertTrue("로그인에 실패했습니다" in output.out)
        assertFalse(user.loginId in output.all || user.password in output.all)
    }

    @Test
    fun `login ignores a cookie that is still valid`() {
        val user = store.addUser(passwords)
        val session = user.openSession(port)
        val response = request(
            port, "POST", "/api/v1/auth/login", "Cookie", session.cookie,
            body = Contracts.json.writeValueAsString(mapOf("loginId" to user.loginId, "password" to user.password)),
        )
        assertEquals(200, response.statusCode())
    }

    @Test
    fun `session returns the same csrf token without a new cookie`() {
        val session = store.addUser(passwords).openSession(port)
        val response = request(port, "GET", "/api/v1/auth/session", "Cookie", session.cookie)
        assertEquals(200, response.statusCode())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("SessionInfo"), body))
        assertEquals(session.csrfToken, body["csrfToken"].asString())
        assertEquals(emptyList<String>(), response.headers().allValues("Set-Cookie"))
    }

    @Test
    fun `totp cannot be enrolled without a server key`() {
        val user = store.addUser(passwords)
        val response = postAuth(port, user.openSession(port), "mfa/totp", "password", user.password)
        assertError(409, "MFA_STATE_CONFLICT", response)
    }

    @Test
    fun `logout ends the session and clears the cookie`() {
        val session = store.addUser(passwords).openSession(port)
        val response = request(port, "POST", "/api/v1/auth/logout", *session.headers)
        assertEquals(204, response.statusCode())
        val cookie = response.headers().allValues("Set-Cookie").single()
        assertEquals("cf_session=", cookie.substringBefore(';'))
        assertEquals(true, "Max-Age=0" in cookie.split("; "))
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *session.headers))
    }
}
