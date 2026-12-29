package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.service.MfaService
import foundry.domainlayer.auth.application.service.OpenedSession
import foundry.domainlayer.auth.domain.model.Session
import foundry.global.web.TextField
import foundry.global.web.readTextFields
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Duration

private const val PATH = "/api/v1/auth/mfa"

/** 인증 앱의 6자리나 복구 코드. */
private val CODE = TextField("code", 6..19, Regex("[0-9]{6}|[A-Za-z2-7]{4}(-?[A-Za-z2-7]{4}){3}"))
private val APP_CODE = TextField("code", 6..6, Regex("[0-9]{6}"))

class TotpEnrollmentInfo(val secret: String, val otpauthUri: String)

class TotpConfirmation(val session: SessionInfo, val recoveryCodes: List<String>)

class RecoveryCodes(val recoveryCodes: List<String>)

/** 비밀값과 복구 코드는 한 번만 나간다. Spring Security 가 모든 응답에 `Cache-Control: no-store` 를 붙인다. */
@RestController
@Profile("api")
class MfaController(
    private val mfa: MfaService,
    private val properties: AuthProperties,
    private val addresses: ClientAddress,
) {
    @PostMapping("$PATH/verify", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun verify(@AuthenticationPrincipal session: Session, request: HttpServletRequest): ResponseEntity<SessionInfo> {
        val opened = mfa.verify(session, request.code(CODE), request.traceId)
        return opened.toResponse(opened.session.toInfo())
    }

    @PostMapping("$PATH/totp", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun startEnrollment(@AuthenticationPrincipal session: Session, request: HttpServletRequest): TotpEnrollmentInfo {
        val password = request.readTextFields(PASSWORD).getValue("password")
        requirePasswordLimit(password)
        val enrollment = mfa.startEnrollment(session, password, addresses.clientOf(request))
        return TotpEnrollmentInfo(enrollment.secret, enrollment.otpauthUri)
    }

    @PostMapping("$PATH/totp/confirm", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun confirmEnrollment(
        @AuthenticationPrincipal session: Session,
        request: HttpServletRequest,
    ): ResponseEntity<TotpConfirmation> {
        val (opened, recoveryCodes) = mfa.confirmEnrollment(session, request.code(APP_CODE), request.traceId)
        return opened.toResponse(TotpConfirmation(opened.session.toInfo(), recoveryCodes))
    }

    @PostMapping("$PATH/totp/disable", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun disable(@AuthenticationPrincipal session: Session, request: HttpServletRequest): SessionInfo =
        mfa.disable(session, request.code(CODE), request.traceId).toInfo()

    @PostMapping("$PATH/recovery-codes", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun replaceRecoveryCodes(@AuthenticationPrincipal session: Session, request: HttpServletRequest) =
        RecoveryCodes(mfa.replaceRecoveryCodes(session, request.code(CODE), request.traceId))

    private fun HttpServletRequest.code(field: TextField) = readTextFields(field).getValue(field.name)

    /** 토큰을 바꿔도 세션의 만료 시각은 그대로라 남은 시간만큼만 쿠키를 둔다. 둘 다 DB 시각이다. */
    private fun <T : Any> OpenedSession.toResponse(body: T): ResponseEntity<T> {
        val remaining = Duration.between(session.mfa.verifiedAt, session.expiresAt)
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, properties.sessionCookie(token, remaining))
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
    }
}
