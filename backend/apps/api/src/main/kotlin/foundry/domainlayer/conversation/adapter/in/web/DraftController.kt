package foundry.domainlayer.conversation.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.application.service.readRevisionDraft
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.contentHash
import foundry.domainlayer.conversation.application.service.DraftPick
import foundry.domainlayer.conversation.application.service.DraftService
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.ErrorDetail
import foundry.global.web.InvalidRequestException
import foundry.global.web.LargeBodies
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.expectedVersion
import foundry.global.web.idempotencyKey
import foundry.global.web.parseJsonObject
import foundry.global.web.parseUuid
import foundry.global.web.problems
import foundry.global.web.readTextFields
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

private val MESSAGE_ID = TextField("messageId", 36..36, UUID_TEXT)
private val CONTENT_ID = TextField("contentId", 36..36, UUID_TEXT)
private val SCENE_ID = TextField("sceneId", 36..36, UUID_TEXT)
private const val DRAFT = "draft"
private val PICK_FIELDS = listOf(MESSAGE_ID, CONTENT_ID)
private val DRAFT_CHECKS: Map<String, (JsonNode?) -> String?> =
    PICK_FIELDS.associate { field -> field.name to { node: JsonNode? -> field.problem(node) } } +
        (DRAFT to { node: JsonNode? -> if (node == null || node.isObject) null else "객체여야 합니다" })

/** 콘텐츠와 그 현재 revision. 재전송에는 처음 답한 값 그대로다. */
class DraftSavedResponse(
    val contentId: UUID,
    val version: Int,
    val state: ContentState,
    val revisionId: UUID,
    val revisionNo: Int,
    val contentHash: String,
    val created: Boolean,
)

@RestController
@Profile("api")
class DraftController(
    private val drafts: DraftService,
    private val json: JsonMapper,
    private val bodies: LargeBodies,
) {
    @PostMapping("/api/v1/conversations/{conversationId}/drafts", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun saveDraft(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val conversation = parseUuid("conversationId", conversationId)
        val key = request.idempotencyKey()
        val expected = request.expectedVersion()
        drafts.requireEditable(session.actor, conversation)
        val full = { ContentStateConflictException("서버가 받는 큰 요청이 많습니다. 잠시 뒤 다시 보내 주세요") }
        return bodies.receive(request.inputStream, full) { bytes ->
            val root = parseJsonObject(bytes) { it.problems(DRAFT_CHECKS) }
            val body = PICK_FIELDS.associate { it.name to it.text(root[it.name]) }
            val draft = root[DRAFT]?.let(::parseDraft)
            save("saveDraft", "drafts", session, conversation, key, expected, request.traceId, body, draft)
        }
    }

    @PostMapping("/api/v1/conversations/{conversationId}/scene-drafts", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun saveSceneDraft(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val conversation = parseUuid("conversationId", conversationId)
        val key = request.idempotencyKey()
        val expected = request.expectedVersion()
        val body = request.readTextFields(MESSAGE_ID, CONTENT_ID, SCENE_ID)
        return save("saveSceneDraft", "scene-drafts", session, conversation, key, expected, request.traceId, body)
    }

    private fun save(
        operation: String,
        path: String,
        session: Session,
        conversation: UUID,
        key: String,
        expected: Int,
        traceId: String,
        body: Map<String, String>,
        draft: RevisionDraft? = null,
    ): ResponseEntity<String> {
        // 같은 키를 다른 버전이나 내용에 다시 쓴 요청이 지난 응답을 받지 않게 한다
        val hashed = body + (HttpHeaders.IF_MATCH to "$expected") + ("contentHash" to draft?.let(::contentHash))
        return drafts.save(
            session.actor,
            conversation,
            DraftPick(
                messageId = UUID.fromString(body.getValue(MESSAGE_ID.name)),
                contentId = UUID.fromString(body.getValue(CONTENT_ID.name)),
                sceneId = body[SCENE_ID.name]?.let(UUID::fromString),
                draft = draft,
            ),
            expected,
            IdempotentRequest(operation, key, requestHash("POST", "/api/v1/conversations/$conversation/$path", hashed)),
            traceId,
        ) { content, created -> content.toStored(created) }.toResponseEntity()
    }

    private fun parseDraft(node: JsonNode): RevisionDraft {
        val reading = readRevisionDraft(node)
        return reading.value
            ?: throw InvalidRequestException(reading.problems.map { (path, reason) -> ErrorDetail("/$DRAFT$path", reason) })
    }

    private fun Content.toStored(created: Boolean): StoredResponse {
        val revision = checkNotNull(currentRevision)
        val saved = DraftSavedResponse(id, version, state, revision.id, revision.revisionNo, revision.contentHash, created)
        return StoredResponse(
            (if (created) HttpStatus.CREATED else HttpStatus.OK).value(),
            json.writeValueAsString(saved),
            location = if (created) "/api/v1/contents/$id/revisions/${revision.revisionNo}" else null,
        )
    }
}
