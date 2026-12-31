package foundry.domainlayer.conversation.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.conversation.application.service.ResearchDraftService
import foundry.domainlayer.conversation.application.service.ResearchPick
import foundry.domainlayer.conversation.application.service.SavedResearch
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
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
import java.util.UUID

private val MESSAGE_ID = TextField("messageId", 36..36, UUID_TEXT)
private val TOPIC_ID = TextField("topicId", 36..36, UUID_TEXT)

/** 재전송에는 처음 답한 값 그대로다. */
class ResearchDraftSavedResponse(
    val topicId: UUID,
    val researchRevision: Int,
    val claimCount: Int,
    val evidenceCount: Int,
    val carriedEvidenceCount: Int,
)

@RestController
@Profile("api")
class ResearchDraftController(private val drafts: ResearchDraftService, private val json: JsonMapper) {
    @PostMapping(
        "/api/v1/conversations/{conversationId}/research-drafts", consumes = [MediaType.APPLICATION_JSON_VALUE],
    )
    fun saveResearchDraft(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val conversation = parseUuid("conversationId", conversationId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(MESSAGE_ID, TOPIC_ID)
        val hash = requestHash("POST", "/api/v1/conversations/$conversation/research-drafts", body)
        return drafts.save(
            session.actor,
            conversation,
            ResearchPick(
                messageId = UUID.fromString(body.getValue(MESSAGE_ID.name)),
                topicId = UUID.fromString(body.getValue(TOPIC_ID.name)),
            ),
            IdempotentRequest("saveResearchDraft", key, hash),
            request.traceId,
        ) { it.toStored() }.toResponseEntity()
    }

    private fun SavedResearch.toStored() = StoredResponse(
        HttpStatus.CREATED.value(),
        json.writeValueAsString(
            ResearchDraftSavedResponse(topicId, researchRevision, claimCount, evidenceCount, carriedEvidenceCount),
        ),
        location = "/api/v1/topics/$topicId/research?researchRevision=$researchRevision",
    )
}
