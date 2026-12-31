package foundry.domainlayer.publishing.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.publishing.application.service.FinalReviews
import foundry.domainlayer.publishing.domain.model.FinalReview
import foundry.domainlayer.publishing.domain.model.FinalVideo
import foundry.global.web.parseUuid
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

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

class FinalReviewResponse(
    val contentId: UUID, val state: ContentState, val video: FinalReviewVideoResponse?, val problems: List<FinalReviewProblemResponse>,
)

@RestController
@Profile("api")
class FinalReviewController(private val reviews: FinalReviews) {
    @GetMapping("/api/v1/contents/{contentId}/final-review")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable contentId: String): FinalReviewResponse =
        reviews.get(session.actor, parseUuid("contentId", contentId)).toResponse()

    private fun FinalReview.toResponse() = FinalReviewResponse(
        content.id, content.state, video?.toResponse(), problems.map { FinalReviewProblemResponse(it.sceneNo, it.reason) },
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
}
