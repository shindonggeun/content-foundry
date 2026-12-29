package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.assertError
import foundry.support.request
import foundry.support.sendHead
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort

/** 인증 없이 열리는 경로는 health 조회와 로그인뿐이다. 로그인은 [AuthControllerTest] 가 본다. */
@ApiServerTest
class SecurityTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    @Test
    fun `health is public and hides component details`() {
        val response = request(port, "GET", "/actuator/health")
        assertEquals(200, response.statusCode())
        val body = Contracts.json.readTree(response.body())
        assertEquals("UP", body["status"].asString())
        assertEquals(emptySet<String>(), body.propertyNames().toSet() - setOf("status", "groups"))
    }

    // 마지막 줄은 방화벽이 거절해 오류 디스패치를 거친다
    @ParameterizedTest
    @CsvSource(
        "GET, /api/v1/channels",
        "POST, /api/v1/channels",
        "POST, /api/v1/channels/00000000-0000-4000-8000-000000000001/discovery-runs",
        "GET, /api/v1/jobs/00000000-0000-4000-8000-000000000001",
        "POST, /api/v1/jobs/00000000-0000-4000-8000-000000000001/retry",
        "POST, /api/v1/jobs/00000000-0000-4000-8000-000000000001/cancel",
        "POST, /api/v1/jobs/00000000-0000-4000-8000-000000000001/reconcile",
        "POST, /api/v1/assets/uploads",
        "GET, /api/v1/assets/00000000-0000-4000-8000-000000000001",
        "PUT, /api/v1/assets/00000000-0000-4000-8000-000000000001/content",
        "GET, /api/v1/assets/00000000-0000-4000-8000-000000000001/content",
        "POST, /api/v1/assets/00000000-0000-4000-8000-000000000001/complete",
        "PATCH, /api/v1/contents/00000000-0000-4000-8000-000000000001",
        "DELETE, /api/v1/channels/00000000-0000-4000-8000-000000000001",
        "POST, /api/v1/auth/logout",
        "GET, /api/v1/auth/session",
        "GET, /api/v1/auth/sessions",
        "DELETE, /api/v1/auth/sessions/00000000-0000-4000-8000-000000000001",
        "POST, /api/v1/auth/mfa/verify",
        "POST, /api/v1/auth/mfa/totp",
        "POST, /api/v1/auth/mfa/totp/confirm",
        "POST, /api/v1/auth/mfa/totp/disable",
        "POST, /api/v1/auth/mfa/recovery-codes",
        "GET, /api/v1/auth/login",
        "GET, /no-such-path",
        "GET, /",
        "GET, /error",
        "GET, /login",
        "GET, /actuator",
        "GET, /actuator/env",
        "GET, /actuator/prometheus",
        "GET, /actuator/metrics",
        "GET, /metrics",
        "GET, /actuator/health/liveness",
        "POST, /actuator/health",
        "GET, /api/v1/channels;x=1",
    )
    fun `everything else needs authentication`(method: String, path: String) = assertUnauthorized(method, path)

    @Test
    fun `unverified credentials are ignored`() {
        assertUnauthorized("GET", "/api/v1/channels", "Authorization", "Bearer not-a-real-token")
        assertUnauthorized("GET", "/api/v1/channels", "Authorization", "Basic dXNlcjpwYXNzd29yZA==")
        listOf("", "not-a-token", "A".repeat(43)).forEach { token ->
            assertUnauthorized("GET", "/api/v1/channels", "Cookie", "cf_session=$token")
            // 세션이 없으면 CSRF 토큰보다 인증을 먼저 묻는다
            assertUnauthorized("POST", "/api/v1/channels", "Cookie", "cf_session=$token", "X-CSRF-Token", "x")
        }
    }

    @Test
    fun `changes need the csrf token of the same session`() {
        val (session, other) = List(2) { store.addUser(passwords).openSession(port) }
        val tokens = listOf(null, "", "wrong", other.csrfToken, session.csrfToken.uppercase())
        listOf(
            "POST /api/v1/auth/logout",
            "POST /api/v1/auth/mfa/totp",
            "DELETE /api/v1/auth/sessions/00000000-0000-4000-8000-000000000001",
            "POST /api/v1/channels",
            "POST /api/v1/channels/00000000-0000-4000-8000-000000000001/discovery-runs",
            "POST /api/v1/jobs/00000000-0000-4000-8000-000000000001/retry",
            "POST /api/v1/jobs/00000000-0000-4000-8000-000000000001/cancel",
            "POST /api/v1/jobs/00000000-0000-4000-8000-000000000001/reconcile",
            "POST /api/v1/assets/uploads",
            "PUT /api/v1/assets/00000000-0000-4000-8000-000000000001/content",
            "POST /api/v1/assets/00000000-0000-4000-8000-000000000001/complete",
            "DELETE /no-such-path",
        ).forEach { target ->
            val (method, path) = target.split(" ")
            tokens.forEach { token ->
                val csrf = token?.let { arrayOf("X-CSRF-Token", it) }.orEmpty()
                assertError(403, "CSRF_TOKEN_INVALID", request(port, method, path, "Cookie", session.cookie, *csrf))
            }
        }
        // 거절된 로그아웃은 세션을 끝내지 않는다. 조회에는 토큰이 필요 없다
        assertEquals(200, request(port, "GET", "/api/v1/auth/session", "Cookie", session.cookie).statusCode())
    }

    /** 본문을 보내지 않고 응답을 기다린다. 서버가 본문을 먼저 읽으면 시간 초과로 실패한다. */
    @Test
    fun `refused requests are answered before their body arrives`() {
        // multipart 기본 상한(10MB)보다 작아야 한다. 넘으면 읽지 않고 거절돼 설정이 켜져 있어도 통과한다
        val body = "Content-Length: 1000000"
        val form = sendHead(port, "PUT /api/v1/channels HTTP/1.1", body, "Content-Type: application/x-www-form-urlencoded")
        assertTrue(form.startsWith("HTTP/1.1 401 "), form)
        val upload = sendHead(port, "PUT /api/v1/assets/00000000-0000-4000-8000-000000000001/content HTTP/1.1", body)
        assertTrue(upload.startsWith("HTTP/1.1 401 "), upload)
        val login = "POST /api/v1/auth/login HTTP/1.1"
        val multipart = sendHead(port, login, body, "Content-Type: multipart/form-data; boundary=x")
        assertTrue(multipart.startsWith("HTTP/1.1 400 ") && "VALIDATION_FAILED" in multipart, multipart)
    }

    @Test
    fun `health does not depend on the session store`() {
        val session = store.addUser(passwords).openSession(port)
        store.unavailable = true
        try {
            assertEquals(200, request(port, "GET", "/actuator/health", "Cookie", session.cookie).statusCode())
        } finally {
            store.unavailable = false
        }
    }

    @Test
    fun `trace id is created by the server`() {
        val sent = "11111111-1111-4111-8111-111111111111"
        val ids = List(2) { traceId(request(port, "GET", "/api/v1/channels", "X-Trace-Id", sent).body()) }
        assertNotEquals(ids[0], ids[1])
        assertEquals(false, sent in ids)
    }

    private fun assertUnauthorized(method: String, path: String, vararg headers: String) {
        val response = request(port, method, path, *headers)
        assertEquals(401, response.statusCode())
        assertEquals("Session", response.headers().firstValue("WWW-Authenticate").orElse(null))
        assertEquals(emptyList<String>(), response.headers().allValues("Set-Cookie"))
        val expected = """{"code":"AUTHENTICATION_REQUIRED","message":"인증이 필요합니다",""" +
            """"traceId":"${traceId(response.body())}","details":[]}"""
        assertEquals(Contracts.json.readTree(expected), Contracts.json.readTree(response.body()))
    }

    private fun traceId(body: String) = Contracts.json.readTree(body)["traceId"].asString()
}
