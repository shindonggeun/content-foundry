package foundry.domainlayer.topic.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.topic.application.service.TopicService
import foundry.domainlayer.topic.domain.model.NewTopic
import foundry.domainlayer.topic.domain.model.Topic
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.ONE_LINE_TEXT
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private val TITLE = TextField("title", 1..200, ONE_LINE_TEXT)
private val BRIEF = TextField("brief", 1..4000, MULTI_LINE_TEXT, required = false)

class TopicResponse(
    val topicId: UUID,
    val channelId: UUID,
    val title: String,
    val brief: String?,
    val status: TopicStatus,
    val createdAt: Instant,
)

@RestController
@Profile("api")
class TopicController(private val topics: TopicService, private val json: JsonMapper) {
    @PostMapping("/api/v1/channels/{channelId}/topics", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val channel = parseUuid("channelId", channelId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(TITLE, BRIEF)
        return topics.create(
            session.actor,
            channel,
            NewTopic(body.getValue("title"), body["brief"]),
            IdempotentRequest("createTopic", key, requestHash("POST", "/api/v1/channels/$channel/topics", body)),
            request.traceId,
        ) {
            StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(it.toResponse()))
        }.toResponseEntity()
    }

    private fun Topic.toResponse() = TopicResponse(id, channelId, title, brief, status, createdAt)
}
