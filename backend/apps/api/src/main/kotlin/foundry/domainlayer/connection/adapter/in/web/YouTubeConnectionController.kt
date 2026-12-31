package foundry.domainlayer.connection.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.connection.application.service.YouTubeCallback
import foundry.domainlayer.connection.application.service.YouTubeConnecting
import foundry.domainlayer.connection.application.service.YouTubeConnectionView
import foundry.domainlayer.connection.application.service.YouTubeConnections
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.connection.domain.model.YouTubeConnectionStatus
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.time.Instant
import java.util.UUID

private const val PATH = "/api/v1/channels/{channelId}/connections/youtube"

private val CONNECTION_ID = TextField("connectionId", 36..36, UUID_TEXT)
private val YOUTUBE_CHANNEL_ID = TextField("youtubeChannelId", 24..24, Regex("UC[0-9A-Za-z_-]{22}"))

class YouTubeConnectionResponse(
    val available: Boolean,
    val status: YouTubeConnectionStatus,
    val connectionId: UUID?,
    val youtubeChannelId: String?,
    val youtubeChannelTitle: String?,
    val previousYoutubeChannelId: String?,
    val authorizedAt: Instant?,
    val confirmedAt: Instant?,
    val remoteRevocation: RemoteRevocation?,
)

/** [authorizeUrl] 에만 `client_id` 와 일회용 `state` 가 있다. 화면은 여는 데만 쓴다. */
class YouTubeSignInResponse(val authorizeUrl: String, val expiresAt: Instant)

/** 채널의 권한과 최근 2단계 인증은 유스케이스가 확인한다. 토큰을 받거나 주는 경로는 없다. */
@RestController
@Profile("api")
class YouTubeConnectionController(
    private val connecting: YouTubeConnecting,
    private val connections: YouTubeConnections,
) {
    @GetMapping(PATH)
    fun get(@AuthenticationPrincipal session: Session, @PathVariable channelId: String) =
        connections.view(session.actor, parseUuid("channelId", channelId)).toResponse()

    @PostMapping(PATH)
    fun start(@AuthenticationPrincipal session: Session, @PathVariable channelId: String): YouTubeSignInResponse {
        val started = connecting.start(session, parseUuid("channelId", channelId))
        return YouTubeSignInResponse(started.authorizeUri.toString(), started.expiresAt)
    }

    @PutMapping("$PATH/confirmation", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun confirm(
        @AuthenticationPrincipal session: Session, @PathVariable channelId: String, request: HttpServletRequest,
    ): YouTubeConnectionResponse {
        val id = parseUuid("channelId", channelId)
        val fields = request.readTextFields(CONNECTION_ID, YOUTUBE_CHANNEL_ID)
        val connectionId = UUID.fromString(fields.getValue(CONNECTION_ID.name))
        return connections.confirm(session, id, connectionId, fields.getValue(YOUTUBE_CHANNEL_ID.name), request.traceId).toResponse()
    }

    @DeleteMapping(PATH)
    fun disconnect(@AuthenticationPrincipal session: Session, @PathVariable channelId: String, request: HttpServletRequest) =
        connections.disconnect(session, parseUuid("channelId", channelId), request.traceId).toResponse()

    /**
     * Google 이 브라우저를 돌려보내는 곳. 다른 사이트에서 오지만 최상위 GET 이라 `SameSite=Lax` 세션 쿠키가 온다.
     * 돌아갈 주소는 앱 안의 두 경로뿐이고, 채널은 요청이 아니라 시작할 때 저장한 것이다.
     */
    @GetMapping("/api/v1/oauth/google/callback")
    fun callback(
        @AuthenticationPrincipal session: Session,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) error: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Unit> {
        val landing = connecting.finish(session, YouTubeCallback(state, code, error), request.traceId)
        val screen = landing.channelId?.let { "/channels/settings?id=$it&" } ?: "/channels?"
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .location(URI("${screen}youtube=${landing.result.code}"))
            // 이 주소에 든 code 와 state 를 다음 화면에 넘기지 않는다
            .header("Referrer-Policy", "no-referrer")
            .build()
    }

    private fun YouTubeConnectionView.toResponse() = YouTubeConnectionResponse(
        available,
        connection?.status ?: YouTubeConnectionStatus.DISCONNECTED,
        connection?.connectionId,
        connection?.channel?.id,
        connection?.channel?.title,
        connection?.replacedChannelId,
        connection?.authorizedAt,
        connection?.confirmedAt,
        connection?.remoteRevocation,
    )
}
