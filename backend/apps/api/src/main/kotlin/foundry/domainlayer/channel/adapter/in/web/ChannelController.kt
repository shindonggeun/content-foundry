package foundry.domainlayer.channel.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.application.port.out.Channel
import foundry.domainlayer.channel.application.port.out.NewChannel
import foundry.domainlayer.channel.application.service.ChannelService
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.TextField
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseLimit
import foundry.global.web.readTextFields
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private const val PATH = "/api/v1/channels"
private val SLUG = TextField("slug", 1..80, Regex("[a-z0-9]+(-[a-z0-9]+)*"))
private val LOCALE = TextField("locale", 2..35)
private val ZONE_ID = TextField("zoneId", 1..80)

class ChannelResponse(
    val channelId: UUID,
    val slug: String,
    val locale: String,
    val zoneId: String,
    val createdAt: Instant,
)

class ChannelPageResponse(val items: List<ChannelResponse>, val nextCursor: String?)

@RestController
@Profile("api")
class ChannelController(private val channels: ChannelService, private val json: JsonMapper) {
    @GetMapping(PATH)
    fun list(
        @AuthenticationPrincipal session: Session,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): ChannelPageResponse {
        // cursor 는 앞 쪽의 마지막 slug 다
        if (cursor != null && SLUG.problem(cursor) != null) invalid("cursor", "앞 응답의 nextCursor 여야 합니다")
        val page = channels.list(session.actor, cursor, parseLimit(limit))
        return ChannelPageResponse(page.items.map { it.toResponse() }, page.nextCursor)
    }

    @PostMapping(PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(@AuthenticationPrincipal session: Session, request: HttpServletRequest): ResponseEntity<String> {
        val key = request.idempotencyKey()
        val body = request.readTextFields(SLUG, LOCALE, ZONE_ID)
        return channels.create(
            session.actor,
            NewChannel(body.getValue("slug"), body.getValue("locale"), body.getValue("zoneId")),
            IdempotentRequest("createChannel", key, requestHash("POST", PATH, body)),
            request.traceId,
        ) {
            StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(it.toResponse()))
        }.toResponseEntity()
    }

    private fun Channel.toResponse() = ChannelResponse(id, slug, locale, zoneId, createdAt)
}
