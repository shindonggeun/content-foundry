package foundry.support

import foundry.domainlayer.auth.domain.model.Totp
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.jdbc.core.simple.JdbcClient
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64

/** 테스트마다 새로 만드는 `AUTH_MFA_ENCRYPTION_KEY`. */
fun randomMfaKey(): String = Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

/** 인증 앱이 [at] 에 보여 주는 코드. [secret] 은 등록을 시작할 때 받은 Base32 다. */
fun totpCode(secret: String, at: Instant, steps: Long = 0): String =
    Totp.code(decodeBase32(secret), Totp.step(at) + steps)

fun decodeBase32(text: String): ByteArray = text
    .map { "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(it).toString(2).padStart(5, '0') }
    .joinToString("").chunked(8).map { it.toInt(2).toByte() }.toByteArray()

/** DB 시각의 코드. 앞서 쓴 단계를 지워 30초를 기다리지 않고 이어서 확인할 수 있게 한다. */
fun JdbcClient.freshTotpCode(user: TestUser, secret: String): String {
    sql("UPDATE user_mfa SET last_used_step = 0 WHERE user_id = ?").param(user.id).update()
    return totpCode(secret, sql("SELECT now()").query(OffsetDateTime::class.java).single().toInstant())
}

fun postAuth(port: Int, session: TestSession, path: String, field: String, value: String): HttpResponse<String> =
    request(
        port, "POST", "/api/v1/auth/$path", *session.headers,
        body = Contracts.json.writeValueAsString(mapOf(field to value)),
    )

fun verifyMfa(port: Int, session: TestSession, code: String) = postAuth(port, session, "mfa/verify", "code", code)

fun confirmTotp(port: Int, session: TestSession, code: String) =
    postAuth(port, session, "mfa/totp/confirm", "code", code)

/** 등록을 시작하고 비밀값을 돌려준다. */
fun TestUser.startTotp(port: Int, session: TestSession): String {
    val response = postAuth(port, session, "mfa/totp", "password", password)
    assertEquals(200, response.statusCode(), response.body())
    return Contracts.json.readTree(response.body())["secret"].asString()
}

/** 새 쿠키를 받았으면 새 쿠키와 새 CSRF 토큰의 세션. [body] 는 `SessionInfo` 의 위치다. */
fun TestSession.after(response: HttpResponse<String>, body: String = ""): TestSession {
    assertEquals(200, response.statusCode(), response.body())
    val cookie = response.headers().firstValue("Set-Cookie").map { it.substringBefore(';') }.orElse(cookie)
    return TestSession(cookie, Contracts.json.readTree(response.body()).at("$body/csrfToken").asString())
}

fun recoveryCodes(response: HttpResponse<String>): List<String> {
    assertEquals(200, response.statusCode(), response.body())
    return Contracts.json.readTree(response.body())["recoveryCodes"].values().map { it.asString() }
}
