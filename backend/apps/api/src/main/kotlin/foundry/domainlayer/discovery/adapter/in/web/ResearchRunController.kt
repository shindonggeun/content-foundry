package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.discovery.application.service.ResearchRunService
import foundry.domainlayer.discovery.domain.model.HeldClaim
import foundry.domainlayer.discovery.domain.model.ResearchRun
import foundry.domainlayer.discovery.domain.model.ResearchRunPosition
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.global.web.parseLimit
import foundry.global.web.parseTimeCursor
import foundry.global.web.parseUuid
import foundry.global.web.timeCursor
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

class ResearchRunPageResponse(val items: List<ResearchRunResponse>, val nextCursor: String?)

/** [runId] 는 작업의 ID 와 같다. */
class ResearchRunResponse(
    val runId: UUID,
    val status: JobStatus,
    val startedBy: String,
    val baseResearchRevision: Int,
    val stage: String,
    val rewriteCount: Int,
    val conversationId: UUID?,
    val researchRevision: Int?,
    val draftMessageId: UUID?,
    val outcome: String?,
    val holdReason: String?,
    val heldClaims: List<HeldClaimResponse>,
    val createdAt: Instant,
    val updatedAt: Instant,
    val endedAt: Instant?,
)

class HeldClaimResponse(val claim: Int, val evidence: Int?, val reason: String, val statement: String)

/** 접수는 `ResearchJobController` 가 맡는다. */
@RestController
@Profile("api")
class ResearchRunController(private val runs: ResearchRunService) {
    @GetMapping("/api/v1/topics/{topicId}/research-runs")
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable topicId: String,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): ResearchRunPageResponse {
        val page = runs.list(
            session.actor,
            parseUuid("topicId", topicId),
            cursor?.let { parseTimeCursor(it, ::ResearchRunPosition) },
            parseLimit(limit),
        )
        return ResearchRunPageResponse(page.items.map { it.toResponse() }, page.next?.let { timeCursor(it.createdAt, it.id) })
    }

    private fun ResearchRun.toResponse() = ResearchRunResponse(
        runId = id,
        status = status,
        startedBy = startedBy,
        baseResearchRevision = baseResearchRevision,
        stage = stage,
        rewriteCount = rewriteCount,
        conversationId = conversationId,
        researchRevision = researchRevision,
        draftMessageId = draftMessageId,
        outcome = outcome,
        holdReason = holdReason,
        heldClaims = heldClaims.map { it.toResponse() },
        createdAt = createdAt,
        updatedAt = updatedAt,
        endedAt = endedAt,
    )

    private fun HeldClaim.toResponse() = HeldClaimResponse(claim, evidence, reason, statement)
}
