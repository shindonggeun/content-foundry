package foundry.domainlayer.channel.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.application.port.out.MemberChannel
import foundry.domainlayer.channel.application.port.out.NewChannel
import foundry.domainlayer.channel.application.service.ChannelService
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.domainlayer.channel.domain.model.channelNameProblem
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import foundry.global.web.TextField
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseLimit
import foundry.global.web.parseUuid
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
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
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
private val NAME_TEXT = ONE_LINE_TEXT.withoutHiddenText()
private val NAME = TextField("name", 1..100, NAME_TEXT)
private val OPTIONAL_NAME = TextField("name", 1..100, NAME_TEXT, required = false)

class ChannelResponse(
    val channelId: UUID,
    val slug: String,
    val name: String,
    val locale: String,
    val zoneId: String,
    val createdAt: Instant,
    val archivedAt: Instant?,
    val myRole: ChannelRole,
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
        @RequestParam(required = false) archived: String? = null,
    ): ChannelPageResponse {
        // cursor 는 앞 쪽의 마지막 slug 다
        if (cursor != null && SLUG.problem(cursor) != null) invalid("cursor", "앞 응답의 nextCursor 여야 합니다")
        val page = channels.list(
            session.actor, cursor, parseLimit(limit),
            archived?.let { it.toBooleanStrictOrNull() ?: invalid("archived", "true 나 false 여야 합니다") } ?: false,
        )
        return ChannelPageResponse(page.items.map { it.toResponse() }, page.nextCursor)
    }

    @PostMapping(PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(@AuthenticationPrincipal session: Session, request: HttpServletRequest): ResponseEntity<String> {
        val key = request.idempotencyKey()
        val body = request.readTextFields(SLUG, LOCALE, ZONE_ID, OPTIONAL_NAME)
        val name = body["name"]?.also(::requireChannelName)
        return channels.create(
            session.actor,
            NewChannel(body.getValue("slug"), name, body.getValue("locale"), body.getValue("zoneId")),
            IdempotentRequest("createChannel", key, requestHash("POST", PATH, body)),
            request.traceId,
        ) {
            StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(it.toResponse()))
        }.toResponseEntity()
    }

    @PatchMapping("$PATH/{channelId}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun update(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ChannelResponse {
        val id = parseUuid("channelId", channelId)
        val name = request.readTextFields(NAME).getValue("name").also(::requireChannelName)
        return channels.rename(session.actor, id, name, request.traceId).toResponse()
    }

    private fun MemberChannel.toResponse() = channel.run {
        ChannelResponse(id, slug, name, locale, zoneId, createdAt, archivedAt, role)
    }
}

private fun requireChannelName(name: String) {
    channelNameProblem(name)?.let { invalid("/name", it) }
}
