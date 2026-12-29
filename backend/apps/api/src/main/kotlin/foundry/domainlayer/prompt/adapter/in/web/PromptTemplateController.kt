package foundry.domainlayer.prompt.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.prompt.application.service.PromptTemplateService
import foundry.domainlayer.prompt.domain.model.PromptTemplate
import foundry.domainlayer.prompt.domain.model.PromptTemplatePosition
import foundry.domainlayer.prompt.domain.model.PromptTemplateSummary
import foundry.domainlayer.prompt.domain.model.PromptText
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.MULTI_LINE_TEXT_WITH_TABS
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import foundry.global.web.TextField
import foundry.global.web.expectedVersion
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseLimit
import foundry.global.web.parseTimeCursor
import foundry.global.web.parseUuid
import foundry.global.web.readJsonObject
import foundry.global.web.readTextFields
import foundry.global.web.timeCursor
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import foundry.global.web.unknownFields
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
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
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private const val TEMPLATES = "/api/v1/channels/{channelId}/prompt-templates"
private const val TEMPLATE = "/api/v1/prompt-templates/{templateId}"
private val NAME = TextField("name", 1..100, ONE_LINE_TEXT.withoutHiddenText())
private val BODY = TextField("body", 1..6000, MULTI_LINE_TEXT_WITH_TABS.withoutHiddenText())
private const val VARIABLES = "variables"

class PromptTemplateSummaryResponse(
    val templateId: UUID,
    val name: String,
    val version: Int,
    val archivedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

class PromptTemplatePageResponse(val items: List<PromptTemplateSummaryResponse>, val nextCursor: String?)

class PromptTemplateResponse(
    val templateId: UUID,
    val channelId: UUID,
    val version: Int,
    val name: String,
    val body: String,
    val variables: List<String>,
    val channelVariables: List<String>,
    val archivedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

class PromptPreviewResponse(val text: String, val textHash: String)

@RestController
@Profile("api")
class PromptTemplateController(private val templates: PromptTemplateService, private val json: JsonMapper) {
    @PostMapping(TEMPLATES, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val channel = parseUuid("channelId", channelId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(NAME, BODY)
        val hash = requestHash("POST", "/api/v1/channels/$channel/prompt-templates", body)
        return templates.create(
            session.actor,
            channel,
            body.getValue(NAME.name),
            body.getValue(BODY.name),
            IdempotentRequest("createPromptTemplate", key, hash),
            request.traceId,
        ) {
            StoredResponse(
                HttpStatus.CREATED.value(),
                json.writeValueAsString(it.toResponse()),
                location = "/api/v1/prompt-templates/${it.summary.id}",
            )
        }.toResponseEntity()
    }

    @GetMapping(TEMPLATES)
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        @RequestParam(required = false) archived: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): PromptTemplatePageResponse {
        val page = templates.list(
            session.actor,
            parseUuid("channelId", channelId),
            archived?.let { it.toBooleanStrictOrNull() ?: invalid("archived", "true 나 false 여야 합니다") } ?: false,
            cursor?.let { parseTimeCursor(it, ::PromptTemplatePosition) },
            parseLimit(limit),
        )
        return PromptTemplatePageResponse(
            page.items.map { it.toResponse() },
            page.next?.let { timeCursor(it.createdAt, it.id) },
        )
    }

    @GetMapping(TEMPLATE)
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable templateId: String,
        response: HttpServletResponse,
    ): PromptTemplateResponse = templates.get(session.actor, parseUuid("templateId", templateId)).current(response)

    @GetMapping("$TEMPLATE/versions/{version}")
    fun getVersion(
        @AuthenticationPrincipal session: Session,
        @PathVariable templateId: String,
        @PathVariable version: String,
    ): PromptTemplateResponse =
        templates.getVersion(session.actor, parseUuid("templateId", templateId), parseVersion(version)).toResponse()

    /** 쓰는 것이 없어 멱등 키를 받지 않는다. */
    @PostMapping("$TEMPLATE/versions/{version}/preview", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun preview(
        @AuthenticationPrincipal session: Session,
        @PathVariable templateId: String,
        @PathVariable version: String,
        request: HttpServletRequest,
    ): PromptPreviewResponse {
        val template = parseUuid("templateId", templateId)
        val number = parseVersion(version)
        val body = request.readJsonObject {
            it.unknownFields(setOf(VARIABLES)) + variableProblems(it[VARIABLES], "/$VARIABLES")
        }
        val prompt = templates.preview(session.actor, template, number, body[VARIABLES].toVariables())
        return PromptPreviewResponse(prompt.text, prompt.textHash)
    }

    @PutMapping(TEMPLATE, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun update(
        @AuthenticationPrincipal session: Session,
        @PathVariable templateId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PromptTemplateResponse {
        val template = parseUuid("templateId", templateId)
        val expected = request.expectedVersion()
        val body = request.readTextFields(NAME, BODY)
        return templates.save(
            session.actor, template, expected, body.getValue(NAME.name), body.getValue(BODY.name), request.traceId,
        ).current(response)
    }

    /** 요청 본문은 없다. 여러 번 보내도 결과가 같아 멱등 키를 받지 않는다. */
    @PutMapping("$TEMPLATE/archive")
    fun archive(
        @AuthenticationPrincipal session: Session,
        @PathVariable templateId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PromptTemplateResponse = templates
        .setArchived(session.actor, parseUuid("templateId", templateId), archived = true, request.traceId)
        .current(response)

    @DeleteMapping("$TEMPLATE/archive")
    fun restore(
        @AuthenticationPrincipal session: Session,
        @PathVariable templateId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PromptTemplateResponse = templates
        .setArchived(session.actor, parseUuid("templateId", templateId), archived = false, request.traceId)
        .current(response)

    /**
     * 변경 요청의 If-Match 에 넣을 ETag 를 붙인다. 보관은 버전을 올리지 않으므로, `ResponseEntity` 의 ETag 를 쓰면
     * 보관한 뒤의 조건부 조회에 304 로 답한다.
     */
    private fun PromptTemplate.current(response: HttpServletResponse): PromptTemplateResponse {
        response.setHeader(HttpHeaders.ETAG, "\"${summary.version}\"")
        return toResponse()
    }

    /** `+1` 이나 `01` 은 받지 않는다. 한 버전의 경로는 하나다. */
    private fun parseVersion(value: String): Int = value.toIntOrNull()?.takeIf { it >= 1 && "$it" == value }
        ?: invalid("version", "1 이상의 정수여야 합니다")

    private fun PromptTemplate.toResponse(): PromptTemplateResponse {
        val text = PromptText(body)
        return PromptTemplateResponse(
            templateId = summary.id,
            channelId = channelId,
            version = summary.version,
            name = summary.name,
            body = body,
            variables = text.variables,
            channelVariables = text.channelVariables,
            archivedAt = summary.archivedAt,
            createdAt = summary.createdAt,
            updatedAt = summary.updatedAt,
        )
    }

    private fun PromptTemplateSummary.toResponse() = PromptTemplateSummaryResponse(
        templateId = id,
        name = name,
        version = version,
        archivedAt = archivedAt,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
