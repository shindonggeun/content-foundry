package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.EvidenceDecision
import foundry.domainlayer.discovery.application.service.EvidenceApprovals
import foundry.domainlayer.discovery.application.service.NewEvidenceDecision
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import foundry.global.web.IntegerField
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
import java.time.Instant
import java.util.UUID

private val DECISION = TextField("decision", 1..16, Regex(ApprovalDecision.entries.joinToString("|")))
private val SUBJECT_VERSION = IntegerField("subjectVersion", 1L..Int.MAX_VALUE)
private val SUBJECT_HASH = TextField("subjectHash", 64..64, Regex("[0-9a-f]{64}"))
private val LAST_DECISION_ID = TextField("lastDecisionId", 36..36, UUID_TEXT, required = false)
private val NOTES = TextField("notes", 1..2000, MULTI_LINE_TEXT.withoutHiddenText(), required = false)

/** `contracts/openapi.yaml` 의 `Approval`. [subjectId] 는 주제, [subjectVersion] 은 조사 회차다. */
class EvidenceApprovalResponse(
    val approvalId: UUID,
    val subjectId: UUID,
    val subjectVersion: Int,
    val subjectHash: String,
    val decision: ApprovalDecision,
    val decidedAt: Instant,
)

@RestController
@Profile("api")
class EvidenceApprovalController(private val approvals: EvidenceApprovals, private val json: JsonMapper) {
    @PostMapping("/api/v1/topics/{topicId}/evidence-approvals", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun decide(
        @AuthenticationPrincipal session: Session,
        @PathVariable topicId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val topic = parseUuid("topicId", topicId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(DECISION, SUBJECT_VERSION, SUBJECT_HASH, LAST_DECISION_ID, NOTES)
        val reviewed = NewEvidenceDecision(
            decision = ApprovalDecision.valueOf(body.getValue(DECISION.name)),
            researchRevision = body.getValue(SUBJECT_VERSION.name).toInt(),
            subjectHash = body.getValue(SUBJECT_HASH.name),
            lastDecisionId = body[LAST_DECISION_ID.name]?.let(UUID::fromString),
            notes = body[NOTES.name],
        )
        val hash = requestHash("POST", "/api/v1/topics/$topic/evidence-approvals", body)
        return approvals.decide(
            session.actor, topic, reviewed, IdempotentRequest("approveEvidence", key, hash), request.traceId,
        ) { StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(it.toResponse())) }.toResponseEntity()
    }

    private fun EvidenceDecision.toResponse() =
        EvidenceApprovalResponse(id, topicId, researchRevision, subjectHash, decision, decidedAt)
}
