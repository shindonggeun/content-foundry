package foundry.domainlayer.connection.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.connection.application.service.ChatGptAppSignIn
import foundry.domainlayer.connection.application.service.ChatGptConnections
import foundry.domainlayer.connection.application.service.ConnectionState
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.global.web.ErrorDetail
import foundry.global.web.InvalidRequestException
import foundry.global.web.TextField
import foundry.global.web.readTextFields
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.MediaType
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

private const val PATH = "/api/v1/provider-connections/chatgpt"
private const val CONSENT_PATH = "$PATH/scheduled-use-consent"
private const val SIGN_IN_PATH = "$PATH/sign-in"

private val CALLBACK_URL = TextField("callbackUrl", 1..4096)

class ProviderConnectionResponse(
    val status: ConnectionStatus,
    val connectedAt: Instant?,
    val lastRefreshedAt: Instant?,
    val scheduledUseConsentedAt: Instant?,
    val remoteRevocation: RemoteRevocation?,
)

/** [signInUrl] 에만 `client_id` 와 `state` 가 있다. 화면은 여는 데만 쓴다. */
class ChatGptSignInResponse(val signInUrl: String, val expiresAt: Instant)

/**
 * 관리자 확인은 두 유스케이스가 한다. 로그인에는 최근 2단계 인증을 요구하지 않는다(ADR-065). 토큰을 받는 경로는 없다.
 * Spring Security 가 모든 응답에 `Cache-Control: no-store` 를 붙인다.
 */
@RestController
@Profile("api")
class ProviderConnectionController(
    private val connections: ChatGptConnections,
    private val signIn: ChatGptAppSignIn,
) {
    @GetMapping(PATH)
    fun get(@AuthenticationPrincipal session: Session) = connections.status(session.actor).toResponse()

    @PostMapping(SIGN_IN_PATH)
    fun startSignIn(@AuthenticationPrincipal session: Session): ChatGptSignInResponse {
        val started = signIn.start(session)
        return ChatGptSignInResponse(started.signInUri.toString(), started.expiresAt)
    }

    @PostMapping("$SIGN_IN_PATH/complete", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun completeSignIn(@AuthenticationPrincipal session: Session, request: HttpServletRequest): ProviderConnectionResponse {
        return signIn.complete(session, request.callbackUrl(), request.traceId).toResponse()
    }

    @DeleteMapping(PATH)
    fun disconnect(@AuthenticationPrincipal session: Session, request: HttpServletRequest) =
        connections.disconnect(session, request.traceId).toResponse()

    @PutMapping(CONSENT_PATH)
    fun consent(@AuthenticationPrincipal session: Session, request: HttpServletRequest) =
        connections.consentToScheduledUse(session, request.traceId).toResponse()

    @DeleteMapping(CONSENT_PATH)
    fun withdrawConsent(@AuthenticationPrincipal session: Session, request: HttpServletRequest) =
        connections.withdrawScheduledUse(session.actor, request.traceId).toResponse()

    /** 모르는 필드의 이름은 되돌려주지 않는다. 주소를 이름 자리에 넣은 본문일 수 있다. */
    private fun HttpServletRequest.callbackUrl(): String = try {
        readTextFields(CALLBACK_URL).getValue(CALLBACK_URL.name)
    } catch (e: InvalidRequestException) {
        val (known, unknown) = e.details.partition { it.path in setOf("", "/${CALLBACK_URL.name}") }
        throw InvalidRequestException(if (unknown.isEmpty()) known else known + ErrorDetail("", unknown.first().reason))
    }

    private fun ConnectionState.toResponse() =
        ProviderConnectionResponse(status, connectedAt, lastRefreshedAt, scheduledUseConsentedAt, remoteRevocation)
}
