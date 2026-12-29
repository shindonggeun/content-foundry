package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.discovery.application.service.TopicSourceService
import foundry.domainlayer.discovery.domain.model.MAX_URL_LENGTH
import foundry.domainlayer.discovery.domain.model.TopicSource
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import foundry.global.web.TextField
import foundry.global.web.idempotencyKey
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private const val SOURCES = "/api/v1/channels/{channelId}/topic-sources"
private val NAME = TextField("name", 1..100, ONE_LINE_TEXT.withoutHiddenText())

/** 형식만 본다. 읽을 수 있는 주소인지는 서비스가 422 로 답한다. */
private val URL = TextField("url", 1..MAX_URL_LENGTH, ONE_LINE_TEXT)

class TopicSourceResponse(
    val sourceId: UUID,
    val channelId: UUID,
    val name: String,
    val url: String,
    val archivedAt: Instant?,
    val createdAt: Instant,
)

class TopicSourceListResponse(val items: List<TopicSourceResponse>)

@RestController
@Profile("api")
class TopicSourceController(private val sources: TopicSourceService, private val json: JsonMapper) {
    @PostMapping(SOURCES, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun register(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val channel = parseUuid("channelId", channelId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(NAME, URL)
        val hash = requestHash("POST", "/api/v1/channels/$channel/topic-sources", body)
        return sources.register(
            session.actor,
            channel,
            body.getValue(NAME.name),
            body.getValue(URL.name),
            IdempotentRequest("registerTopicSource", key, hash),
            request.traceId,
        ) {
            StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(it.toResponse()))
        }.toResponseEntity()
    }

    @GetMapping(SOURCES)
    fun list(@AuthenticationPrincipal session: Session, @PathVariable channelId: String): TopicSourceListResponse =
        TopicSourceListResponse(sources.list(session.actor, parseUuid("channelId", channelId)).map { it.toResponse() })

    /** 요청 본문은 없다. 여러 번 보내도 결과가 같아 멱등 키를 받지 않는다. */
    @PutMapping("/api/v1/topic-sources/{sourceId}/archive")
    fun archive(
        @AuthenticationPrincipal session: Session,
        @PathVariable sourceId: String,
        request: HttpServletRequest,
    ): TopicSourceResponse =
        sources.archive(session.actor, parseUuid("sourceId", sourceId), request.traceId).toResponse()

    private fun TopicSource.toResponse() = TopicSourceResponse(id, channelId, name, url, archivedAt, createdAt)
}
