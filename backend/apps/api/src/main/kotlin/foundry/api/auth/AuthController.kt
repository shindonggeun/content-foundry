package foundry.api.auth

import foundry.api.SESSION_COOKIE
import foundry.api.TextField
import foundry.api.invalid
import foundry.api.readTextFields
import foundry.application.auth.AuthService
import foundry.application.auth.Session
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal val LOGIN_ID = TextField("loginId", 3..100, Regex("[A-Za-z0-9][A-Za-z0-9._@-]*"))

/** BCrypt 는 72바이트 뒤를 버리므로 넘는 비밀번호를 받지 않는다. */
internal const val MAX_PASSWORD_BYTES = 72
internal fun fitsPasswordLimit(password: String) = password.toByteArray().size <= MAX_PASSWORD_BYTES
private val PASSWORD = TextField("password", 1..MAX_PASSWORD_BYTES)

class SessionInfo(val user: SessionUser, val csrfToken: String, val expiresAt: Instant)

class SessionUser(val userId: UUID, val loginId: String, val admin: Boolean)

@RestController
@Profile("api")
class AuthController(private val auth: AuthService, private val properties: AuthProperties) {
    /** JSON 만 받는다. 다른 사이트의 폼으로는 보낼 수 없다. */
    @PostMapping("/api/v1/auth/login", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun login(request: HttpServletRequest): ResponseEntity<SessionInfo> {
        val body = request.readTextFields(LOGIN_ID, PASSWORD)
        val password = body.getValue("password")
        if (!fitsPasswordLimit(password)) invalid("/password", "UTF-8 로 ${MAX_PASSWORD_BYTES}바이트까지입니다")
        val opened = auth.login(body.getValue("loginId"), password)
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, cookie(opened.token, properties.sessionTtl))
            .contentType(MediaType.APPLICATION_JSON)
            .body(opened.session.toInfo())
    }

    @PostMapping("/api/v1/auth/logout")
    fun logout(@AuthenticationPrincipal session: Session): ResponseEntity<Void> {
        auth.logout(session)
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO)).build()
    }

    /** 화면이 새로 고침 뒤 CSRF 토큰을 다시 얻는 경로다. */
    @GetMapping("/api/v1/auth/session")
    fun session(@AuthenticationPrincipal session: Session): SessionInfo = session.toInfo()

    /** Domain 을 적지 않아 다른 하위 도메인으로 보내지 않는다. */
    private fun cookie(token: String, maxAge: Duration): String = ResponseCookie.from(SESSION_COOKIE, token)
        .httpOnly(true)
        .secure(properties.cookieSecure)
        .path("/")
        .sameSite("Lax")
        .maxAge(maxAge)
        .build().toString()

    private fun Session.toInfo() =
        SessionInfo(SessionUser(actor.userId, actor.loginId, actor.admin), csrfToken, expiresAt)
}
