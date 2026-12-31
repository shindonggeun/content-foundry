package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.EvidenceDecision
import foundry.domainlayer.discovery.application.service.CheckedClaim
import foundry.domainlayer.discovery.application.service.CheckedEvidence
import foundry.domainlayer.discovery.application.service.CheckedResearch
import foundry.domainlayer.discovery.application.service.TopicResearchService
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.OmittedRefutation
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.global.web.ErrorDetail
import foundry.global.web.invalid
import foundry.global.web.parseUuid
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

/** 조사한 적이 없으면 [topicId] 말고는 모두 null 이다. */
class TopicResearchResponse(
    val topicId: UUID,
    val latestRevision: Int?,
    val lastDecision: LastEvidenceDecisionResponse?,
    val research: ResearchResponse?,
)

/** [approvalId] 를 승인 요청의 `lastDecisionId` 로 보낸다. */
class LastEvidenceDecisionResponse(
    val approvalId: UUID,
    val researchRevision: Int,
    val decision: ApprovalDecision,
    val decidedAt: Instant,
)

/** [approvalProblems] 는 지난 회차면 null 이고, 최근 회차인데 비어 있으면 승인할 수 있다. */
class ResearchResponse(
    val researchRevision: Int,
    val checkedAt: Instant,
    val claims: List<ResearchClaimResponse>,
    val omittedRefutationCount: Int,
    val omittedRefutations: List<OmittedRefutationResponse>,
    val evidenceSubjectHash: String,
    val approvalProblems: List<ErrorDetail>?,
    val effectiveApprovalId: UUID?,
)

/** [researchRevision] 은 이 주장이 마지막으로 있던 회차다. */
class OmittedRefutationResponse(
    val researchRevision: Int,
    val claimId: UUID,
    val version: Int,
    val statement: String,
    val scope: String,
    val refutingEvidenceCount: Int,
    val confirmed: Boolean,
)

class ResearchClaimResponse(
    val claimId: UUID,
    val version: Int,
    val statement: String,
    val scope: String,
    val type: ClaimType,
    val verificationStatus: VerificationStatus,
    val evidence: List<ResearchEvidenceResponse>,
)

/** [url] 부터는 근거가 제안한 값이 아니라 저장된 원문 버전의 값이다. */
class ResearchEvidenceResponse(
    val sourceVersionId: UUID,
    val locator: String,
    val relation: EvidenceRelation,
    val url: String,
    val provider: PageProvider,
    val versionNo: Int,
    val fetchedAt: Instant,
    val review: EvidenceReviewResponse?,
)

class EvidenceReviewResponse(
    val finding: EvidenceFinding,
    val locatorConfirmed: Boolean,
    val rightsConfirmed: Boolean,
    val superseded: Boolean,
    val originId: UUID,
    val expiresAt: Instant?,
)

@RestController
@Profile("api")
class TopicResearchController(private val service: TopicResearchService) {
    @GetMapping("/api/v1/topics/{topicId}/research")
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable topicId: String,
        @RequestParam(required = false) researchRevision: String?,
    ): TopicResearchResponse {
        val topic = parseUuid("topicId", topicId)
        val result = service.get(session.actor, topic, researchRevision?.let(::parseRevision))
        return TopicResearchResponse(
            result.topicId, result.latestRevision, result.lastDecision?.toResponse(), result.research?.toResponse(),
        )
    }

    /** +1 이나 01 은 받지 않는다. */
    private fun parseRevision(value: String): Int =
        value.toIntOrNull()?.takeIf { it >= 1 && "$it" == value } ?: invalid("researchRevision", "1 이상의 정수여야 합니다")

    private fun CheckedResearch.toResponse() = ResearchResponse(
        researchRevision, checkedAt, claims.map { it.toResponse() },
        omittedRefutations.total, omittedRefutations.claims.map { it.toResponse() },
        evidenceSubjectHash = subjectHash,
        // 승인할 때의 422 와 같은 위치다. 경로 매개변수만 이름 그대로 적는다
        approvalProblems = approval?.problems?.map { (name, reason) -> ErrorDetail(if (name == "topicId") name else "/$name", reason) },
        effectiveApprovalId = approval?.effective?.id,
    )

    private fun EvidenceDecision.toResponse() = LastEvidenceDecisionResponse(id, researchRevision, decision, decidedAt)

    private fun OmittedRefutation.toResponse() = OmittedRefutationResponse(
        researchRevision, subject.claimId, subject.version, subject.statement, subject.scope, refutingEvidenceCount,
        confirmed,
    )

    private fun CheckedClaim.toResponse() = ResearchClaimResponse(
        claimId = subject.claimId,
        version = subject.version,
        statement = subject.statement,
        scope = subject.scope,
        type = subject.type,
        verificationStatus = status,
        evidence = evidence.map { it.toResponse() },
    )

    private fun CheckedEvidence.toResponse() = ResearchEvidenceResponse(
        sourceVersionId = item.sourceVersionId,
        locator = item.locator,
        relation = item.relation,
        url = page.url,
        provider = page.provider,
        versionNo = page.versionNo,
        fetchedAt = page.fetchedAt,
        review = review?.toResponse(),
    )

    private fun SourceReview.toResponse() = EvidenceReviewResponse(
        finding = finding,
        locatorConfirmed = locatorConfirmed,
        rightsConfirmed = rightsConfirmed,
        superseded = source.superseded,
        originId = source.originId,
        expiresAt = expiresAt,
    )
}
