package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.service.AuthService
import foundry.domainlayer.auth.application.service.OpenedSession
import foundry.domainlayer.auth.domain.model.Session
import foundry.global.web.CheckedTextField
import foundry.global.web.ErrorDetail
import foundry.global.web.InvalidRequestException
import foundry.global.web.TextField
import foundry.global.web.invalid
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal val LOGIN_ID = TextField("loginId", 3..100, Regex("[A-Za-z0-9][A-Za-z0-9._@-]*"))

/** BCrypt 는 72바이트 뒤를 버리므로 넘는 비밀번호를 받지 않는다. */
internal const val MAX_PASSWORD_BYTES = 72
internal const val MIN_NEW_PASSWORD_LENGTH = 12

private fun passwordLengthProblem(password: String): String? =
    if (password.toByteArray().size > MAX_PASSWORD_BYTES) "UTF-8 로 ${MAX_PASSWORD_BYTES}바이트까지입니다" else null

internal fun newPasswordProblem(password: String): String? =
    if (password.length < MIN_NEW_PASSWORD_LENGTH) "${MIN_NEW_PASSWORD_LENGTH}자 이상이어야 합니다"
    else passwordLengthProblem(password)

internal val PASSWORD = TextField("password", 1..MAX_PASSWORD_BYTES)
internal fun requirePasswordLimit(password: String) {
    passwordLengthProblem(password)?.let { invalid("/password", it) }
}

private val CURRENT_PASSWORD = CheckedTextField("currentPassword") {
    if (it.isEmpty()) "비밀번호를 적어야 합니다" else passwordLengthProblem(it)
}
private val NEW_PASSWORD = CheckedTextField("newPassword", ::newPasswordProblem)
private val PASSWORD_CHANGE_PATHS = setOf("/currentPassword", "/newPassword")

class SessionInfo(val user: SessionUser, val csrfToken: String, val expiresAt: Instant, val mfa: SessionMfa)

class SessionUser(val userId: UUID, val loginId: String, val admin: Boolean)

class SessionMfa(val enrolled: Boolean, val pending: Boolean, val verifiedAt: Instant?)

class DeviceList(val items: List<Device>)

class Device(
    val sessionId: UUID,
    val createdAt: Instant,
    val expiresAt: Instant,
    val current: Boolean,
    val mfaVerified: Boolean,
    val userAgent: String?,
    val clientAddress: String?,
)

@RestController
@Profile("api")
class AuthController(
    private val auth: AuthService,
    private val properties: AuthProperties,
    private val addresses: ClientAddress,
) {
    /** JSON 만 받는다. 다른 사이트의 폼으로는 보낼 수 없다. */
    @PostMapping("/api/v1/auth/login", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun login(request: HttpServletRequest): ResponseEntity<SessionInfo> {
        val body = request.readTextFields(LOGIN_ID, PASSWORD)
        val password = body.getValue("password")
        requirePasswordLimit(password)
        val opened = auth.login(body.getValue("loginId"), password, addresses.clientOf(request))
        return properties.sessionResponse(opened, opened.session.toInfo())
    }

    @PutMapping("/api/v1/auth/password", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun changePassword(@AuthenticationPrincipal session: Session, request: HttpServletRequest): ResponseEntity<SessionInfo> {
        val body = try {
            request.readTextFields(CURRENT_PASSWORD, NEW_PASSWORD)
        } catch (e: InvalidRequestException) {
            // 필드 이름으로 넘어온 비밀번호도 응답에 돌려주지 않는다
            val details = e.details.map {
                if (it.path.isEmpty() || it.path in PASSWORD_CHANGE_PATHS) it else ErrorDetail("", "모르는 필드입니다")
            }.distinct()
            throw InvalidRequestException(details)
        }
        val opened = auth.changePassword(
            session, body.getValue("currentPassword"), body.getValue("newPassword"),
            addresses.clientOf(request).address, request.traceId,
        )
        return properties.sessionResponse(opened, opened.session.toInfo())
    }

    @PostMapping("/api/v1/auth/logout")
    fun logout(@AuthenticationPrincipal session: Session): ResponseEntity<Void> {
        auth.logout(session)
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, properties.clearedCookie()).build()
    }

    /** 화면이 새로 고침 뒤 CSRF 토큰을 다시 얻는 경로다. */
    @GetMapping("/api/v1/auth/session")
    fun session(@AuthenticationPrincipal session: Session): SessionInfo = session.toInfo()

    @GetMapping("/api/v1/auth/sessions")
    fun sessions(@AuthenticationPrincipal session: Session) = DeviceList(
        auth.listSessions(session).map {
            Device(
                it.sessionId, it.createdAt, it.expiresAt, current = it.sessionId == session.sessionId,
                it.mfaVerified, it.userAgent, it.clientAddress,
            )
        },
    )

    /** 지금 세션을 끝내면 로그아웃처럼 쿠키도 지운다. */
    @DeleteMapping("/api/v1/auth/sessions/{sessionId}")
    fun revokeSession(
        @AuthenticationPrincipal session: Session,
        @PathVariable sessionId: String,
        request: HttpServletRequest,
    ): ResponseEntity<Void> {
        val id = parseUuid("sessionId", sessionId)
        auth.revokeSession(session, id, request.traceId)
        val response = ResponseEntity.noContent()
        if (id == session.sessionId) response.header(HttpHeaders.SET_COOKIE, properties.clearedCookie())
        return response.build()
    }
}

/** Domain 을 적지 않아 다른 하위 도메인으로 보내지 않는다. */
internal fun AuthProperties.sessionCookie(token: String, maxAge: Duration): String =
    ResponseCookie.from(SESSION_COOKIE, token)
        .httpOnly(true)
        .secure(cookieSecure)
        .path("/")
        .sameSite("Lax")
        .maxAge(maxAge)
        .build().toString()

internal fun <T : Any> AuthProperties.sessionResponse(opened: OpenedSession, body: T): ResponseEntity<T> =
    ResponseEntity.ok()
        .header(HttpHeaders.SET_COOKIE, sessionCookie(opened.token, opened.cookieMaxAge))
        .contentType(MediaType.APPLICATION_JSON)
        .body(body)

private fun AuthProperties.clearedCookie() = sessionCookie("", Duration.ZERO)

internal fun Session.toInfo() = SessionInfo(
    SessionUser(actor.userId, actor.loginId, actor.admin),
    csrfToken,
    expiresAt,
    SessionMfa(mfa.enrolled, mfa.pending, mfa.verifiedAt),
)
