package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.application.service.RecentMfaRequiredException
import foundry.global.audit.AuditEvent
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuditStore
import foundry.support.FakeAuthStore
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.after
import foundry.support.assertError
import foundry.support.confirmTotp
import foundry.support.errorWithoutTraceId
import foundry.support.postAuth
import foundry.support.randomMfaKey
import foundry.support.recoveryCodes
import foundry.support.request
import foundry.support.startTotp
import foundry.support.totpCode
import foundry.support.verifyMfa
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/** P1-26, P1-27: TOTP 가 선택일 때의 등록, 확인, 해제와 기기 목록. 동시성과 롤백은 `MfaPostgresTest` 가 본다. */
@ApiServerTest
class MfaControllerTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val audit: FakeAuditStore,
    private val passwords: PasswordHasher,
    private val recentMfa: RecentMfa,
) {
    /** TOTP 를 켠 사용자. [session] 은 켤 때 쓴 세션이다. */
    private class Enrolled(val user: TestUser, val session: TestSession, val secret: String, val codes: List<String>)

    @BeforeEach
    fun clearAttempts() = store.clearAttempts()

    @Test
    fun `enrollment turns on after the code is confirmed and ends other sessions`() {
        val user = store.addUser(passwords)
        val (session, other) = List(2) { user.openSession(port) }
        val started = postAuth(port, session, "mfa/totp", "password", user.password)
        assertBody("TotpEnrollment", started)
        val secret = Contracts.json.readTree(started.body())["secret"].asString()
        assertTrue("secret=$secret&" in started.body())
        assertEquals(false, session.mfa()["enrolled"].asBoolean(), "확인하기 전에는 켜지지 않는다")

        val confirmed = confirmTotp(port, session, totpCode(secret, store.now))
        assertBody("TotpConfirmation", confirmed)
        assertEquals(10, recoveryCodes(confirmed).toSet().size)
        val verified = session.after(confirmed, "/session")
        // 켜기 전에 심거나 훔친 쿠키가 확인된 세션이 되지 않는다
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *session.headers))
        val mfa = verified.mfa()
        assertEquals(listOf(true, false), listOf(mfa["enrolled"].asBoolean(), mfa["pending"].asBoolean()))
        assertEquals(store.now.toString(), mfa["verifiedAt"].asString())
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *other.headers))
        val event = audit.eventsOf(user.id).single()
        assertEquals(listOf("MFA_ENABLED", "USER", user.id, null), event.fields())
    }

    @Test
    fun `an enrolled user is pending until the code is verified`() {
        val enrolled = enroll()
        store.now = store.now.plusSeconds(30)
        val pending = enrolled.user.openSession(port)
        assertEquals(true, pending.mfa()["pending"].asBoolean())
        assertError(401, "MFA_REQUIRED", request(port, "GET", "/api/v1/auth/sessions", *pending.headers))

        val response = verifyMfa(port, pending, totpCode(enrolled.secret, store.now))
        assertBody("SessionInfo", response)
        val cookie = response.headers().allValues("Set-Cookie").single()
        val attributes = cookie.split("; ").drop(1).filterNot { it.startsWith("Expires=") }.toSet()
        assertEquals(setOf("Path=/", "Max-Age=43200", "Secure", "HttpOnly", "SameSite=Lax"), attributes)
        val verified = pending.after(response)
        assertNotEquals(pending.cookie, verified.cookie)
        assertNotEquals(pending.csrfToken, verified.csrfToken)
        assertEquals(false, verified.mfa()["pending"].asBoolean())
        assertEquals(200, request(port, "GET", "/api/v1/auth/sessions", *verified.headers).statusCode())
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *pending.headers))
        val stale = TestSession(verified.cookie, pending.csrfToken)
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "POST", "/api/v1/auth/logout", *stale.headers))
    }

    @Test
    fun `cookie lasts only until the session expires`() {
        val enrolled = enroll()
        val pending = enrolled.user.openSession(port)
        store.now = store.now.plus(Duration.ofHours(2))
        val response = verifyMfa(port, pending, totpCode(enrolled.secret, store.now))
        assertTrue("; Max-Age=36000;" in response.headers().firstValue("Set-Cookie").orElseThrow())
    }

    /** 비밀번호만 아는 사람이 비밀값을 바꿔 2단계를 건너뛰지 못한다. */
    @Test
    fun `a pending session cannot replace an enabled secret`() {
        val enrolled = enroll()
        store.now = store.now.plusSeconds(30)
        val pending = enrolled.user.openSession(port)
        assertError(409, "MFA_STATE_CONFLICT", postAuth(port, pending, "mfa/totp", "password", enrolled.user.password))
        assertError(409, "MFA_STATE_CONFLICT", confirmTotp(port, pending, totpCode(enrolled.secret, store.now)))
        assertEquals(200, verifyMfa(port, pending, totpCode(enrolled.secret, store.now)).statusCode())
    }

    @Test
    fun `a code works once and earlier codes are refused after it`() {
        val enrolled = enroll()
        assertWrongCode(verifyMfa(port, enrolled.session, totpCode(enrolled.secret, store.now)))
        store.now = store.now.plusSeconds(60)
        val session = enrolled.session.after(verifyMfa(port, enrolled.session, totpCode(enrolled.secret, store.now)))
        assertWrongCode(verifyMfa(port, session, totpCode(enrolled.secret, store.now)))
        assertWrongCode(verifyMfa(port, session, totpCode(enrolled.secret, store.now, steps = -1)))
        assertEquals(200, verifyMfa(port, session, totpCode(enrolled.secret, store.now, steps = 1)).statusCode())
    }

    @Test
    fun `a recovery code works once in any case`() {
        val enrolled = enroll()
        val pending = enrolled.user.openSession(port)
        val code = enrolled.codes.first()
        val verified = pending.after(verifyMfa(port, pending, code.uppercase().replace("-", "")))
        assertWrongCode(verifyMfa(port, verified, code))
        assertWrongCode(verifyMfa(port, verified, "a".repeat(16)))
        assertEquals(200, verifyMfa(port, verified, enrolled.codes.last()).statusCode())
        assertEquals(
            listOf("MFA_ENABLED", "MFA_RECOVERY_CODE_USED", "MFA_RECOVERY_CODE_USED"), audit.actionsOf(enrolled.user),
        )
    }

    @Test
    fun `verifying again changes the cookie and renews recent authentication`() {
        val enrolled = enroll()
        val sessionId = enrolled.session.id()
        recentMfa.require(sessionId)
        store.now = store.now.plus(Duration.ofMinutes(10))
        assertThrows(RecentMfaRequiredException::class.java) { recentMfa.require(sessionId) }

        val response = verifyMfa(port, enrolled.session, totpCode(enrolled.secret, store.now))
        assertBody("SessionInfo", response)
        val renewed = enrolled.session.after(response)
        assertEquals(sessionId, renewed.id())
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *enrolled.session.headers))
        recentMfa.require(sessionId)
    }

    @Test
    fun `recent authentication needs an enrolled user`() {
        val sessionId = store.addUser(passwords).openSession(port).id()
        assertThrows(RecentMfaRequiredException::class.java) { recentMfa.require(sessionId) }
        assertThrows(RecentMfaRequiredException::class.java) { recentMfa.require(UUID.randomUUID()) }
    }

    @Test
    fun `disabling removes the secret and the recovery codes and ends other sessions`() {
        val enrolled = enroll()
        val other = enrolled.user.openSession(port)
        assertWrongCode(postAuth(port, enrolled.session, "mfa/totp/disable", "code", "000000"))
        val sessionId = enrolled.session.id()
        val response = postAuth(port, enrolled.session, "mfa/totp/disable", "code", enrolled.codes[0])
        assertBody("SessionInfo", response)
        val mfa = enrolled.session.mfa()
        assertEquals(listOf(false, false), listOf(mfa["enrolled"].asBoolean(), mfa["pending"].asBoolean()))
        assertTrue(mfa["verifiedAt"].isNull)
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *other.headers))
        assertThrows(RecentMfaRequiredException::class.java) { recentMfa.require(sessionId) }
        assertError(409, "MFA_STATE_CONFLICT", verifyMfa(port, enrolled.session, enrolled.codes[1]))
        assertEquals("MFA_DISABLED", audit.actionsOf(enrolled.user).last())
        enroll(enrolled.user, enrolled.session)
    }

    @Test
    fun `new recovery codes replace the old ones`() {
        val enrolled = enroll()
        val response = postAuth(port, enrolled.session, "mfa/recovery-codes", "code", enrolled.codes[0])
        assertBody("RecoveryCodes", response)
        assertWrongCode(verifyMfa(port, enrolled.session, enrolled.codes[1]))
        assertEquals(200, verifyMfa(port, enrolled.session, recoveryCodes(response)[0]).statusCode())
        assertTrue("MFA_RECOVERY_CODES_REPLACED" in audit.actionsOf(enrolled.user))
    }

    @Test
    fun `only the latest enrollment can be confirmed within ten minutes`() {
        val user = store.addUser(passwords)
        val session = user.openSession(port)
        assertError(409, "MFA_STATE_CONFLICT", confirmTotp(port, session, "000000"))
        val first = user.startTotp(port, session)
        val second = user.startTotp(port, session)
        assertWrongCode(confirmTotp(port, session, totpCode(first, store.now)))
        store.now = store.now.plus(Duration.ofMinutes(10))
        assertError(409, "MFA_STATE_CONFLICT", confirmTotp(port, session, totpCode(second, store.now)))
        enroll(user, session)
    }

    @Test
    fun `wrong password at enrollment is counted like a failed login`() {
        val user = store.addUser(passwords)
        val session = user.openSession(port)
        repeat(5) {
            val response = postAuth(port, session, "mfa/totp", "password", "wrong")
            assertError(422, "UNPROCESSABLE_REQUEST", response, "/password")
        }
        assertThrottled(postAuth(port, session, "mfa/totp", "password", user.password))
        assertThrottled(user.login(port))
    }

    /** 세션으로 세면 다시 로그인할 때마다 처음부터 시도할 수 있다. */
    @Test
    fun `wrong codes are counted per user across sessions`() {
        val enrolled = enroll()
        repeat(5) { assertWrongCode(verifyMfa(port, enrolled.user.openSession(port), "a".repeat(16))) }
        assertThrottled(verifyMfa(port, enrolled.user.openSession(port), enrolled.codes[0]))
        store.now = store.now.plusSeconds(5)
        assertEquals(200, verifyMfa(port, enrolled.user.openSession(port), enrolled.codes[0]).statusCode())
        assertWrongCode(verifyMfa(port, enrolled.session, "a".repeat(16)))
    }

    @Test
    fun `malformed codes are not counted`() {
        val session = store.addUser(passwords).openSession(port)
        listOf("", "12345", "1234567", "12345a", "abcd-efgh-2345-678", "abcd-efgh-2345-6781", "abcdefgh--23456723").forEach {
            assertError(400, "VALIDATION_FAILED", verifyMfa(port, session, it), "/code")
        }
        assertError(400, "VALIDATION_FAILED", confirmTotp(port, session, "abcd-efgh-2345-6723"), "/code")
        assertError(400, "VALIDATION_FAILED", postAuth(port, session, "mfa/totp", "password", "가".repeat(25)), "/password")
        assertError(409, "MFA_STATE_CONFLICT", verifyMfa(port, session, "123456"))
    }

    /** 없는 계정, 틀린 비밀번호, 맞는 비밀번호가 401 과 429 에서 구분되지 않는다. */
    @Test
    fun `a blocked login looks the same with or without the account`() {
        val user = store.addUser(passwords)
        val unknown = TestUser.random()
        val failures = List(5) { listOf(user.login(port, password = "wrong"), unknown.login(port)) }.flatten()
        failures.forEach { assertError(401, "AUTHENTICATION_REQUIRED", it) }
        assertEquals(1, failures.map(::errorWithoutTraceId).toSet().size)

        val blocked = listOf(user.login(port), user.login(port, password = "wrong"), unknown.login(port))
        blocked.forEach { assertThrottled(it, seconds = 5) }
        assertEquals(1, blocked.map(::errorWithoutTraceId).toSet().size)
        store.now = store.now.plusMillis(4_001)
        assertThrottled(user.login(port), seconds = 1)
        store.now = store.now.plusMillis(999)
        assertEquals(200, user.login(port).statusCode())
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `nothing secret is logged`(output: CapturedOutput) {
        val enrolled = enroll()
        val pending = enrolled.user.openSession(port)
        assertWrongCode(verifyMfa(port, pending, "a".repeat(16)))
        val verified = pending.after(verifyMfa(port, pending, enrolled.codes[0]))
        val replaced = recoveryCodes(postAuth(port, verified, "mfa/recovery-codes", "code", enrolled.codes[1]))
        repeat(6) { verifyMfa(port, verified, "a".repeat(16)) }
        assertTrue("2단계 인증 코드가 틀렸습니다" in output.out && "시도가 많아 막았습니다" in output.out)
        val secrets = enrolled.codes + replaced + listOf(
            enrolled.secret, totpCode(enrolled.secret, store.now), "a".repeat(16), enrolled.user.password,
            enrolled.user.loginId,
            verified.csrfToken, verified.cookie.substringAfter('='), pending.cookie.substringAfter('='),
        )
        assertEquals(emptyList<String>(), secrets.filter { it in output.all })
    }

    @Test
    fun `sessions are listed and ended one by one`() {
        val user = store.addUser(passwords)
        val current = user.openSession(port, "User-Agent", "browser\t${"x".repeat(300)}")
        store.now = store.now.plusSeconds(1)
        val other = user.openSession(port)
        val list = request(port, "GET", "/api/v1/auth/sessions", *current.headers)
        assertBody("DeviceList", list)
        val items = Contracts.json.readTree(list.body())["items"].values()
        assertEquals(listOf(false, true), items.map { it["current"].asBoolean() })
        assertEquals("127.0.0.1", items.last()["clientAddress"].asString())
        assertEquals("browser" + "x".repeat(193), items.last()["userAgent"].asString())

        val stranger = store.addUser(passwords).openSession(port)
        listOf(stranger.id(), UUID.randomUUID()).forEach { assertError(404, "RESOURCE_NOT_FOUND", end(current, it)) }
        assertEquals(200, request(port, "GET", "/api/v1/auth/session", *stranger.headers).statusCode())
        assertError(400, "VALIDATION_FAILED", end(current, "not-a-uuid"), "sessionId")

        val otherId = other.id()
        val ended = end(current, otherId)
        assertEquals(204, ended.statusCode())
        assertEquals(emptyList<String>(), ended.headers().allValues("Set-Cookie"))
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *other.headers))
        assertError(404, "RESOURCE_NOT_FOUND", end(current, otherId))
        val event = audit.eventsOf(user.id).single()
        assertEquals(listOf("SESSION_REVOKED", "SESSION", otherId, null), event.fields())

        val self = end(current, current.id())
        assertTrue("Max-Age=0" in self.headers().allValues("Set-Cookie").single().split("; "))
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *current.headers))
    }

    private fun enroll(
        user: TestUser = store.addUser(passwords),
        session: TestSession = user.openSession(port),
    ): Enrolled {
        val secret = user.startTotp(port, session)
        val confirmed = confirmTotp(port, session, totpCode(secret, store.now))
        return Enrolled(user, session.after(confirmed, "/session"), secret, recoveryCodes(confirmed))
    }

    private fun AuditEvent.fields() = listOf(action, entityType, entityId, channelId)

    private fun end(session: TestSession, id: Any) =
        request(port, "DELETE", "/api/v1/auth/sessions/$id", *session.headers)

    private fun TestSession.info() =
        Contracts.json.readTree(request(port, "GET", "/api/v1/auth/session", *headers).body())

    private fun TestSession.mfa() = info()["mfa"]

    private fun TestSession.id(): UUID =
        Contracts.json.readTree(request(port, "GET", "/api/v1/auth/sessions", *headers).body())["items"].values()
            .single { it["current"].asBoolean() }["sessionId"].asString().let(UUID::fromString)

    /** 비밀값이 든 응답이 브라우저나 프록시에 남지 않게 한다. */
    private fun assertBody(schema: String, response: HttpResponse<String>) {
        assertEquals(200, response.statusCode(), response.body())
        assertTrue("no-store" in response.headers().firstValue("Cache-Control").orElse(""))
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), body))
    }

    private fun assertWrongCode(response: HttpResponse<String>) {
        assertError(422, "UNPROCESSABLE_REQUEST", response, "/code")
        assertFalse(response.headers().firstValue("Set-Cookie").isPresent)
    }

    private fun assertThrottled(response: HttpResponse<String>, seconds: Int = 5) {
        assertError(429, "TOO_MANY_ATTEMPTS", response)
        assertEquals(seconds.toString(), response.headers().firstValue("Retry-After").orElse(null))
    }

    private companion object {
        val KEY = randomMfaKey()

        @JvmStatic
        @DynamicPropertySource
        fun mfaKey(registry: DynamicPropertyRegistry) = registry.add("AUTH_MFA_ENCRYPTION_KEY") { KEY }
    }
}
