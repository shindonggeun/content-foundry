package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.FinalVideoDecisions
import foundry.domainlayer.content.application.service.RenderingContent
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.FinalVideoDecision
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.publishing.domain.model.FinalReview
import foundry.domainlayer.publishing.domain.model.FinalVideo
import foundry.domainlayer.render.application.service.FinishedRenders
import foundry.domainlayer.render.domain.model.RenderBlock
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 승인을 거절할 때 한 번에 알리는 이유의 수. */
private const val MAX_PROBLEMS = 20

/**
 * 완성본을 본 사람이 보낸 결정. [productionNo], [subjectHash], [lastDecisionId] 는 확인할 때 본 값이다. [lastDecisionId] 는 이 완성본에
 * 마지막으로 내린 결정이고 없었으면 null 이다. 형식은 부르는 쪽이 검증한다.
 */
class NewFinalVideoDecision(
    val decision: ApprovalDecision,
    val productionNo: Int,
    val subjectHash: String,
    val lastDecisionId: UUID?,
    val notes: String?,
)

/** 2차 확인의 대상을 보여 주고 승인과 반려를 받는다(ADR-095). 밖으로 보내는 것은 없다. */
@Service
@Profile("api")
class FinalReviews(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val contents: ContentService,
    private val states: RenderingContent,
    private val productions: Productions,
    private val renders: FinishedRenders,
    private val videos: FinalVideos,
    private val decisions: FinalVideoDecisions,
    private val audit: AuditStore,
) {
    /**
     * 지금 제작의 완성본, 마지막 결정과 승인할 수 없는 이유. 여러 문장으로 읽으므로 한 시점의 값을 본다.
     * 제작이 더 유효하지 않은 것도 이유로 알린다. 접수는 그때 이유 대신 [ApprovalStaleException] 으로 거절한다.
     * @throws ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun get(actor: Actor, contentId: UUID): FinalReview {
        val content = contents.get(actor, contentId)
        val video = videos.find(content) ?: return FinalReview(content, video = null, lastDecision = null, problems = emptyList())
        val lastDecision = decisions.findLatest(content.channelId, video.render.id)
        return FinalReview(content, video, lastDecision, videos.findAllProblems(video, content.state))
    }

    /**
     * 결정, 콘텐츠의 상태, 감사를 한 트랜잭션에 적는다. 승인하면 `APPROVED`, 반려하면 `ASSETS_PENDING` 이다. 작업과 이벤트는 만들지 않는다.
     *
     * 반려는 다음 단계를 열지 않으므로 승인할 수 없는 완성본이나 제작이 더 유효하지 않은 완성본도 받는다.
     * @throws ResourceNotFoundException 완성본이 없거나 채널의 멤버가 아니다
     * @throws foundry.global.error.ActionNotAllowedException 승인할 수 있는 역할이 아니다
     * @throws ContentStateConflictException 완성본의 확인을 기다리는 콘텐츠가 아니거나 보관했다
     * @throws ApprovalStaleException 지금 제작의 완성본이 아니거나, 본 값이 지금과 다르다. 제작이 묶은 승인이 더 유효하지 않은데 승인하려
     *   한 것도 같다
     * @throws UnprocessableRequestException 승인할 수 없는 완성본이다. 제작이 유효하면 이유는 [get] 의 `problems` 와 같다
     */
    @Transactional
    fun decide(
        actor: Actor, renderId: UUID, reviewed: NewFinalVideoDecision, request: IdempotentRequest, traceId: String,
        respond: (FinalVideoDecision) -> StoredResponse,
    ): StoredResponse {
        val render = renders.findByMember(renderId, actor.userId) ?: throw ResourceNotFoundException()
        val channelId = render.channelId
        access.require(actor, channelId, ChannelAction.APPROVE_FINAL_VIDEO)
        val contentId = checkNotNull(productions.find(channelId, render.productionId)).contentId
        return requests.run(RequestScope(actor.userId, channelId), request) {
            productions.lock(channelId, contentId)
            // 같은 키의 앞 요청이나 잠금을 기다리는 사이 권한이 회수됐을 수 있다
            access.require(actor, channelId, ChannelAction.APPROVE_FINAL_VIDEO)
            states.requireActive(channelId, contentId)
            respond(record(actor, contents.get(actor, contentId), renderId, reviewed, traceId))
        }
    }

    /** 콘텐츠와 주제를 잠근 뒤에 부른다. 모두 다시 읽어 판정한다. */
    private fun record(
        actor: Actor, content: Content, renderId: UUID, reviewed: NewFinalVideoDecision, traceId: String,
    ): FinalVideoDecision {
        val (channelId, contentId) = content.channelId to content.id
        val decision = reviewed.decision
        if (content.state.afterFinalVideoDecision(decision) == null) throw ContentStateConflictException(content.state)
        val video = videos.find(content)?.takeIf { it.render.id == renderId && reviewed.covers(it) } ?: throw ApprovalStaleException()
        // 확인한 뒤에 내린 결정을 모르고 덮지 않는다
        if (decisions.findLatest(channelId, renderId)?.id != reviewed.lastDecisionId) throw ApprovalStaleException()
        if (decision == ApprovalDecision.APPROVE) requireApprovable(video, content.state)
        val saved = decisions.record(
            channelId, contentId, renderId, video.production.productionNo, video.subjectHash, decision, reviewed.notes, actor.userId, traceId,
        )
        val action = when (decision) {
            ApprovalDecision.APPROVE -> "FINAL_VIDEO_APPROVED"
            ApprovalDecision.REJECT -> "FINAL_VIDEO_REJECTED"
        }
        val details = mapOf("renderId" to "$renderId", "approvalId" to "${saved.id}")
        audit.record(AuditEvent(actor.userId, channelId, action, "CONTENT", contentId, traceId, details))
        return saved
    }

    private fun requireApprovable(video: FinalVideo, state: ContentState) {
        if (productions.findStop(video.production) != null) throw ApprovalStaleException()
        val problems = videos.findProblems(video, state)
        if (problems.isNotEmpty()) throw UnprocessableRequestException(problems.reasons())
    }

    private fun NewFinalVideoDecision.covers(video: FinalVideo): Boolean =
        productionNo == video.production.productionNo && subjectHash == video.subjectHash

    private fun List<RenderBlock>.reasons(): Map<String, String> =
        groupBy({ it.sceneNo }, { it.reason }).entries.take(MAX_PROBLEMS)
            .associate { (sceneNo, reasons) -> (sceneNo?.let { "scenes/$it" } ?: "renderId") to reasons.joinToString(" · ") }
}
