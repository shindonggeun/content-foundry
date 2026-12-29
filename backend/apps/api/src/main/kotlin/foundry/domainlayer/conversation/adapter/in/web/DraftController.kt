package foundry.domainlayer.conversation.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.conversation.application.service.DraftPick
import foundry.domainlayer.conversation.application.service.DraftService
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.expectedVersion
import foundry.global.web.idempotencyKey
import foundry.global.web.parseUuid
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
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

private val MESSAGE_ID = TextField("messageId", 36..36, UUID_TEXT)
private val CONTENT_ID = TextField("contentId", 36..36, UUID_TEXT)
private val SCENE_ID = TextField("sceneId", 36..36, UUID_TEXT)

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
class DraftController(private val drafts: DraftService, private val json: JsonMapper) {
    @PostMapping("/api/v1/conversations/{conversationId}/drafts", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun saveDraft(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> = save("saveDraft", "drafts", session, conversationId, request, MESSAGE_ID, CONTENT_ID)

    @PostMapping("/api/v1/conversations/{conversationId}/scene-drafts", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun saveSceneDraft(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> =
        save("saveSceneDraft", "scene-drafts", session, conversationId, request, MESSAGE_ID, CONTENT_ID, SCENE_ID)

    private fun save(
        operation: String,
        path: String,
        session: Session,
        conversationId: String,
        request: HttpServletRequest,
        vararg fields: TextField,
    ): ResponseEntity<String> {
        val conversation = parseUuid("conversationId", conversationId)
        val key = request.idempotencyKey()
        val expected = request.expectedVersion()
        val body = request.readTextFields(*fields)
        // 같은 키를 다른 버전에 다시 쓴 요청이 지난 응답을 받지 않게 한다
        val hashed = body + (HttpHeaders.IF_MATCH to "$expected")
        return drafts.save(
            session.actor,
            conversation,
            DraftPick(
                messageId = UUID.fromString(body.getValue(MESSAGE_ID.name)),
                contentId = UUID.fromString(body.getValue(CONTENT_ID.name)),
                sceneId = body[SCENE_ID.name]?.let(UUID::fromString),
            ),
            expected,
            IdempotentRequest(operation, key, requestHash("POST", "/api/v1/conversations/$conversation/$path", hashed)),
            request.traceId,
        ) { content, created -> content.toStored(created) }.toResponseEntity()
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
