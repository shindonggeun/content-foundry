package foundry.domainlayer.prompt.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.prompt.application.service.WritingStyleService
import foundry.domainlayer.prompt.domain.model.WritingStyle
import foundry.domainlayer.prompt.domain.model.WritingStyleValues
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import foundry.global.web.TextField
import foundry.global.web.expectedVersion
import foundry.global.web.parseUuid
import foundry.global.web.readJsonObject
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

private const val PATH = "/api/v1/channels/{channelId}/writing-style"
private const val MAX_AVOID = 20
private val TONE = TextField("tone", 1..1000, MULTI_LINE_TEXT.withoutHiddenText())
private val AUDIENCE = TextField("audience", 1..500, MULTI_LINE_TEXT.withoutHiddenText())
private val AVOIDED = TextField("avoid", 1..100, ONE_LINE_TEXT.withoutHiddenText())
private val CHECKS: Map<String, (JsonNode?) -> String?> =
    mapOf(TONE.name to TONE::problem, AUDIENCE.name to AUDIENCE::problem, AVOIDED.name to ::avoidProblem)

/** 저장한 적이 없으면 [version] 이 0 이고 나머지는 null 이다. */
class WritingStyleResponse(
    val channelId: UUID,
    val version: Int,
    val updatedAt: Instant?,
    val style: WritingStyleBody?,
)

/** 요청 본문과 같은 모양이다. */
class WritingStyleBody(val tone: String, val audience: String, val avoid: List<String>)

@RestController
@Profile("api")
class WritingStyleController(private val styles: WritingStyleService) {
    @GetMapping(PATH)
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
    ): ResponseEntity<WritingStyleResponse> {
        val channel = parseUuid("channelId", channelId)
        return styles.get(session.actor, channel).toResponse(channel)
    }

    @PutMapping(PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun update(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<WritingStyleResponse> {
        val channel = parseUuid("channelId", channelId)
        return styles.save(
            session.actor,
            channel,
            request.expectedVersion(minimum = 0),
            request.readJsonObject(CHECKS).toValues(),
            request.traceId,
        ).toResponse(channel)
    }

    private fun WritingStyle?.toResponse(channelId: UUID): ResponseEntity<WritingStyleResponse> {
        val version = this?.version ?: 0
        val body = this?.values?.let { WritingStyleBody(it.tone, it.audience, it.avoid) }
        return ResponseEntity.ok().eTag("\"$version\"")
            .body(WritingStyleResponse(channelId, version, this?.updatedAt, body))
    }
}

private fun avoidProblem(value: JsonNode?): String? = when {
    value == null || value.isNull -> "필수입니다"
    !value.isArray || value.size() > MAX_AVOID || value.values().any { AVOIDED.problem(it) != null } ||
        value.values().toSet().size < value.size() -> "한 줄 1~100자를 겹치지 않게 ${MAX_AVOID}개까지 적습니다"
    else -> null
}

/** [CHECKS] 를 통과한 본문만 넘긴다. */
private fun JsonNode.toValues() = WritingStyleValues(
    tone = this[TONE.name].stringValue(),
    audience = this[AUDIENCE.name].stringValue(),
    avoid = this[AVOIDED.name].values().map { it.stringValue() },
)
