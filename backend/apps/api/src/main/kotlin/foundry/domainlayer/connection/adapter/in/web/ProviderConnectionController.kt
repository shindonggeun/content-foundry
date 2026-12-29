package foundry.domainlayer.connection.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.connection.application.service.ChatGptConnections
import foundry.domainlayer.connection.application.service.ConnectionState
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

private const val PATH = "/api/v1/provider-connections/chatgpt"
private const val CONSENT_PATH = "$PATH/scheduled-use-consent"

class ProviderConnectionResponse(
    val status: ConnectionStatus,
    val connectedAt: Instant?,
    val lastRefreshedAt: Instant?,
    val scheduledUseConsentedAt: Instant?,
    val remoteRevocation: RemoteRevocation?,
)

/** 관리자와 최근 2단계 인증 확인은 [ChatGptConnections] 가 한다. 로그인은 명령으로만 하고 토큰을 받는 경로는 없다. */
@RestController
@Profile("api")
class ProviderConnectionController(private val connections: ChatGptConnections) {
    @GetMapping(PATH)
    fun get(@AuthenticationPrincipal session: Session) = connections.status(session.actor).toResponse()

    @DeleteMapping(PATH)
    fun disconnect(@AuthenticationPrincipal session: Session, request: HttpServletRequest) =
        connections.disconnect(session, request.traceId).toResponse()

    @PutMapping(CONSENT_PATH)
    fun consent(@AuthenticationPrincipal session: Session, request: HttpServletRequest) =
        connections.consentToScheduledUse(session, request.traceId).toResponse()

    @DeleteMapping(CONSENT_PATH)
    fun withdrawConsent(@AuthenticationPrincipal session: Session, request: HttpServletRequest) =
        connections.withdrawScheduledUse(session.actor, request.traceId).toResponse()

    private fun ConnectionState.toResponse() =
        ProviderConnectionResponse(status, connectedAt, lastRefreshedAt, scheduledUseConsentedAt, remoteRevocation)
}
