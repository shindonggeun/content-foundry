package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.after
import foundry.support.assertError
import foundry.support.confirmTotp
import foundry.support.postAuth
import foundry.support.randomMfaKey
import foundry.support.recoveryCodes
import foundry.support.request
import foundry.support.startTotp
import foundry.support.totpCode
import foundry.support.verifyMfa
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource

/** P1-26: 2단계 인증이 필수면 비밀번호만으로는 업무 API 에 닿지 못한다. */
@ApiServerTest
@TestPropertySource(properties = ["AUTH_MFA_REQUIRED=true"])
class MfaRequiredTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    /** CSRF 토큰이 없어도 2단계 인증을 먼저 묻는다. */
    @ParameterizedTest
    @CsvSource(
        "GET, /api/v1/channels",
        "POST, /api/v1/channels",
        "POST, /api/v1/channels/00000000-0000-4000-8000-000000000001/discovery-runs",
        "GET, /api/v1/jobs/00000000-0000-4000-8000-000000000001",
        "GET, /api/v1/auth/sessions",
        "DELETE, /api/v1/auth/sessions/00000000-0000-4000-8000-000000000001",
        "POST, /api/v1/auth/mfa/totp/disable",
        "POST, /api/v1/auth/mfa/recovery-codes",
        "GET, /api/v1/auth/mfa/verify",
        "POST, /api/v1/auth/mfa/verify/",
        "GET, /no-such-path",
        "GET, /actuator/env",
    )
    fun `a pending session reaches nothing else`(method: String, path: String) {
        val response = request(port, method, path, "Cookie", store.addUser(passwords).openSession(port).cookie)
        assertError(401, "MFA_REQUIRED", response)
        assertEquals("Session", response.headers().firstValue("WWW-Authenticate").orElse(null))
    }

    /** 계약에 경로가 늘면 여기서 함께 검사한다. 대기 세션에 여는 경로는 이 목록과 `SecurityConfig` 를 같이 고친다. */
    @Test
    fun `a pending session reaches no other path in the contract`() {
        val open = setOf(
            "GET /actuator/health",
            "POST /api/v1/auth/login",
            "GET /api/v1/auth/session",
            "POST /api/v1/auth/logout",
            "POST /api/v1/auth/mfa/verify",
            "POST /api/v1/auth/mfa/totp",
            "POST /api/v1/auth/mfa/totp/confirm",
        )
        val operations = Contracts.openApi["paths"].properties().flatMap { (path, methods) ->
            methods.properties().map { (method, _) -> "${method.uppercase()} $path" }
        }
        assertEquals(emptySet<String>(), open - operations.toSet())
        val blocked = operations - open
        // 파일(#42)과 주제·콘텐츠(#62) API 가 빠지면 목록을 잘못 읽은 것이다
        listOf("assets", "topics", "contents").forEach { name -> assertTrue(blocked.any { "/$name" in it }, name) }

        val session = store.addUser(passwords).openSession(port)
        blocked.forEach {
            val (method, path) = it.split(' ')
            // CSRF 토큰을 함께 보내도 2단계 인증 때문에 막힌다
            val target = path.replace(Regex("\\{[^}]+}"), "00000000-0000-4000-8000-000000000001")
            assertError(401, "MFA_REQUIRED", request(port, method, target, *session.headers))
        }
    }

    @Test
    fun `a pending session can look at itself, enroll and log out`() {
        val user = store.addUser(passwords)
        val session = user.openSession(port)
        val info = request(port, "GET", "/api/v1/auth/session", "Cookie", session.cookie)
        assertEquals(true, Contracts.json.readTree(info.body()).at("/mfa/pending").asBoolean())
        assertError(409, "MFA_STATE_CONFLICT", verifyMfa(port, session, "123456"))
        assertError(409, "MFA_STATE_CONFLICT", confirmTotp(port, session, "123456"))
        user.startTotp(port, session)
        listOf("logout", "mfa/verify", "mfa/totp", "mfa/totp/confirm").forEach {
            assertError(403, "CSRF_TOKEN_INVALID", request(port, "POST", "/api/v1/auth/$it", "Cookie", session.cookie))
        }
        assertEquals(204, request(port, "POST", "/api/v1/auth/logout", *session.headers).statusCode())
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *session.headers))
    }

    /** 거절된 요청의 오류 디스패치가 401 로 바뀌지 않는다. */
    @Test
    fun `an error page keeps its own status`() {
        val session = store.addUser(passwords).openSession(port)
        assertError(400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/auth/session;x=1", *session.headers))
    }

    @Test
    fun `enrollment opens the session with a new cookie and disabling closes it again`() {
        val user = store.addUser(passwords)
        val pending = user.openSession(port)
        val confirmed = confirmTotp(port, pending, totpCode(user.startTotp(port, pending), store.now))
        val verified = pending.after(confirmed, "/session")
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *pending.headers))
        assertEquals(200, request(port, "GET", "/api/v1/auth/sessions", *verified.headers).statusCode())
        assertError(404, "RESOURCE_NOT_FOUND", request(port, "GET", "/no-such-path", *verified.headers))

        val disabled = postAuth(port, verified, "mfa/totp/disable", "code", recoveryCodes(confirmed)[0])
        assertEquals(true, Contracts.json.readTree(disabled.body()).at("/mfa/pending").asBoolean())
        assertError(401, "MFA_REQUIRED", request(port, "GET", "/api/v1/auth/sessions", *verified.headers))
    }

    private companion object {
        val KEY = randomMfaKey()

        @JvmStatic
        @DynamicPropertySource
        fun mfaKey(registry: DynamicPropertyRegistry) = registry.add("AUTH_MFA_ENCRYPTION_KEY") { KEY }
    }
}
