package foundry.domainlayer.publishing.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.FinalVideoDecision
import foundry.domainlayer.publishing.application.service.FinalReviews
import foundry.domainlayer.publishing.application.service.NewFinalVideoDecision
import foundry.domainlayer.publishing.domain.model.FinalReview
import foundry.domainlayer.publishing.domain.model.FinalVideo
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private val DECISION = TextField("decision", 1..16, Regex(ApprovalDecision.entries.joinToString("|")))
private val SUBJECT_VERSION = IntegerField("subjectVersion", 1L..Int.MAX_VALUE)
private val SUBJECT_HASH = TextField("subjectHash", 64..64, Regex("[0-9a-f]{64}"))

/** 처음 확인하는 완성본이면 null 이다. 빼고 보내면 다른 사람의 결정을 모르고 덮을 수 있어 이름은 언제나 있어야 한다. */
private val LAST_DECISION_ID = TextField("lastDecisionId", 36..36, UUID_TEXT, required = true, nullable = true)
private val NOTES = TextField("notes", 1..2000, MULTI_LINE_TEXT.withoutHiddenText(), required = false)

class FinalReviewVideoResponse(
    val renderId: UUID,
    val productionId: UUID,
    val productionNo: Int,
    val revisionId: UUID,
    val revisionNo: Int,
    val assetId: UUID,
    val sha256: String,
    val sizeBytes: Long,
    val durationMs: Int,
    val createdAt: Instant,
    val subjectHash: String,
)

/** [sceneNo] 가 없으면 완성본 전체의 문제다. */
class FinalReviewProblemResponse(val sceneNo: Int?, val reason: String)

/** [subjectId] 는 완성본, [subjectVersion] 은 그 제작의 번호다. */
class FinalVideoDecisionResponse(
    val approvalId: UUID,
    val subjectId: UUID,
    val subjectVersion: Int,
    val subjectHash: String,
    val decision: ApprovalDecision,
    val decidedAt: Instant,
    val notes: String?,
)

class FinalReviewResponse(
    val contentId: UUID,
    val state: ContentState,
    val video: FinalReviewVideoResponse?,
    val lastDecision: FinalVideoDecisionResponse?,
    val problems: List<FinalReviewProblemResponse>,
)

/** `contracts/openapi.yaml` 의 `Approval`. [subjectId] 는 완성본, [subjectVersion] 은 그 제작의 번호다. */
class FinalVideoApprovalResponse(
    val approvalId: UUID,
    val subjectId: UUID,
    val subjectVersion: Int,
    val subjectHash: String,
    val decision: ApprovalDecision,
    val decidedAt: Instant,
)

@RestController
@Profile("api")
class FinalReviewController(private val reviews: FinalReviews, private val json: JsonMapper) {
    @GetMapping("/api/v1/contents/{contentId}/final-review")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable contentId: String): FinalReviewResponse =
        reviews.get(session.actor, parseUuid("contentId", contentId)).toResponse()

    @PostMapping("/api/v1/renders/{renderId}/approvals", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun decide(
        @AuthenticationPrincipal session: Session,
        @PathVariable renderId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val render = parseUuid("renderId", renderId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(DECISION, SUBJECT_VERSION, SUBJECT_HASH, LAST_DECISION_ID, NOTES)
        val reviewed = NewFinalVideoDecision(
            decision = ApprovalDecision.valueOf(body.getValue(DECISION.name)),
            productionNo = body.getValue(SUBJECT_VERSION.name).toInt(),
            subjectHash = body.getValue(SUBJECT_HASH.name),
            lastDecisionId = body[LAST_DECISION_ID.name]?.let(UUID::fromString),
            notes = body[NOTES.name],
        )
        val hash = requestHash("POST", "/api/v1/renders/$render/approvals", body)
        return reviews.decide(session.actor, render, reviewed, IdempotentRequest("approveRender", key, hash), request.traceId) {
            StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(it.toApproval()))
        }.toResponseEntity()
    }

    private fun FinalReview.toResponse() = FinalReviewResponse(
        content.id, content.state, video?.toResponse(), lastDecision?.toResponse(),
        problems.map { FinalReviewProblemResponse(it.sceneNo, it.reason) },
    )

    private fun FinalVideo.toResponse() = FinalReviewVideoResponse(
        renderId = render.id,
        productionId = production.id,
        productionNo = production.productionNo,
        revisionId = revision.id,
        revisionNo = revision.revisionNo,
        assetId = render.assetId,
        sha256 = render.sha256,
        sizeBytes = render.sizeBytes,
        durationMs = render.durationMs,
        createdAt = render.createdAt,
        subjectHash = subjectHash,
    )

    private fun FinalVideoDecision.toResponse() =
        FinalVideoDecisionResponse(id, renderId, productionNo, subjectHash, decision, decidedAt, notes)

    private fun FinalVideoDecision.toApproval() =
        FinalVideoApprovalResponse(id, renderId, productionNo, subjectHash, decision, decidedAt)
}
