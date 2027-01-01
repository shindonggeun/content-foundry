package foundry.domainlayer.production.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.FirstReviewDecisions
import foundry.domainlayer.content.application.service.RenderingContent
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.FirstReviewSubject
import foundry.domainlayer.job.application.service.JobStateConflictException
import foundry.domainlayer.production.application.port.out.AcceptanceSwitch
import foundry.domainlayer.production.application.port.out.GenerationSwitch
import foundry.domainlayer.production.application.port.out.ProductionRendering
import foundry.domainlayer.production.application.port.out.ProductionStore
import foundry.domainlayer.production.application.port.out.SceneAssetStore
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ApprovalStaleException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 완성본을 본 사람이 다시 만들라고 고른 장면. [productionId] 는 그 완성본의 제작이다. */
class ChosenScene(val productionId: UUID, val sceneId: UUID)

/**
 * 완성본에서 앱이 만든 장면 하나만 다시 만든다(ADR-103). 같은 확인으로 새 제작을 만들고, 고르지 않은 장면은 앞 제작의 영상을 그대로 쓴다.
 * 앞 제작과 완성본, 그 승인은 남지만 지금 제작이 바뀌어 새 완성본을 다시 확인해야 한다.
 */
@Service
@Profile("api")
class SceneRemakes(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val contents: ContentService,
    private val productions: Productions,
    private val store: ProductionStore,
    private val sceneAssets: SceneAssetStore,
    private val rendering: ProductionRendering,
    private val decisions: FirstReviewDecisions,
    private val states: RenderingContent,
    private val jobs: ProductionJobs,
    private val audit: AuditStore,
    private val acceptance: AcceptanceSwitch,
    private val generation: GenerationSwitch,
) {
    /**
     * 제작 승인, 새 제작, 다시 쓰는 영상, 고른 장면과 합성의 작업, 명령을 한 트랜잭션에 적는다. 거절하면 아무것도 적지 않는다.
     *
     * 접수하면 지금 제작이 바뀌므로, 같은 완성본을 보고 다시 보내거나 동시에 보낸 다른 요청은 [ApprovalStaleException] 이다.
     * @throws foundry.global.error.ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다
     * @throws foundry.global.error.ActionNotAllowedException 1차 확인을 할 수 있는 역할이 아니다
     * @throws ContentStateConflictException 완성본을 확인하거나 승인하거나 반려한 콘텐츠가 아니다. 지금 제작에 완성본이 없거나 보관한 것도 같다
     * @throws ApprovalStaleException [chosen] 의 제작이 이 콘텐츠의 지금 제작이 아니거나, 그 제작이 더 유효하지 않다
     * @throws UnprocessableRequestException 앱이 만든 장면이 아니거나, 이대로는 완성본을 만들 수 없거나, 장면을 만들 계정이 없다
     * @throws JobStateConflictException 제작을 정지했거나 이 환경이 아직 합성을 받지 않는다
     */
    @Transactional
    fun remake(
        actor: Actor, contentId: UUID, chosen: ChosenScene, request: IdempotentRequest, traceId: String,
        respond: (AcceptedProduction) -> StoredResponse,
    ): StoredResponse {
        val channelId = contents.get(actor, contentId).channelId
        access.requireFirstReviewer(actor, channelId)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            productions.lock(channelId, contentId)
            // 같은 키의 앞 요청이나 잠금을 기다리는 사이 권한이 회수됐을 수 있다
            access.requireFirstReviewer(actor, channelId)
            states.requireActive(channelId, contentId)
            respond(accept(actor, contents.get(actor, contentId), chosen, traceId))
        }
    }

    private fun accept(actor: Actor, content: Content, chosen: ChosenScene, traceId: String): AcceptedProduction {
        val (channelId, contentId) = content.channelId to content.id
        // 다른 완성본을 보고 고른 것이면 그 사이 상태가 어디까지 갔든 답이 같다
        val last = productions.findCurrent(channelId, contentId)?.takeIf { it.id == chosen.productionId } ?: throw ApprovalStaleException()
        if (content.state.afterSceneRemake() == null) throw ContentStateConflictException(content.state)
        if (productions.findStop(last) != null) throw ApprovalStaleException()
        // 합성하기 전에 장면 영상을 바꿨다가 되돌리면 제작은 유효하고 완성본은 없다
        if (!rendering.isFinished(last)) throw ContentStateConflictException(NOT_FINISHED)
        if (!acceptance.isOn()) throw JobStateConflictException()

        val confirmed = productions.getConfirmed(last)
        val scene = confirmed.requireGenerated(chosen.sceneId)
        if (!generation.isOn()) throw refuse(scene, NOT_GENERATING)
        val reused = productions.findGeneratedVideos(last) - scene.id
        val problems = rendering.findProblems(
            channelId, confirmed.scenes, confirmed.captionPresetId, confirmed.narrationTrackId, SceneJobs.MAX_VIDEO_MS, reused,
        )
        if (problems.isNotEmpty()) throw UnprocessableRequestException(problems.reasons())

        states.prepareRemake(channelId, contentId)
        jobs.cancelReplaced(actor.userId, last, continued = false, traceId)
        // 승인 넷이 앞 제작과 모두 같으면 새 제작을 만들 수 없다. 본 것이 같으므로 대상과 해시도 앞의 것과 같다
        val approval = confirmed.target.run {
            decisions.append(
                channelId, FirstReviewSubject.PRODUCTION, id, version, hash, ApprovalDecision.APPROVE, notes = null, actor.userId, traceId,
            )
        }
        val production = store.append(channelId, contentId, last.revisionId, last.approvals.copy(production = approval.id))
        sceneAssets.insertReuses(production, reused)
        val job = jobs.enqueue(actor.userId, production, round = 1, listOf(scene), confirmed.target.version, traceId)
        // APPROVED 면 이 접수가 최종 영상 승인을 거둔 것이다
        val details = mapOf(
            "contentId" to "$contentId", "previousState" to content.state.name, "previousProductionId" to "${last.id}",
            "sceneId" to "${scene.id}", "jobId" to "${job.id}",
        )
        audit.record(AuditEvent(actor.userId, channelId, "SCENE_REMAKE_ACCEPTED", "PRODUCTION", production.id, traceId, details))
        return AcceptedProduction(production, job, finished = false)
    }

    /** 앱이 만든 장면이 아니면 다시 만들어도 같은 완성본이 나온다. */
    private fun ConfirmedProduction.requireGenerated(sceneId: UUID): ProductionScene {
        val scene = scenes.find { it.id == sceneId } ?: throw UnprocessableRequestException(mapOf("sceneId" to "이 제작의 장면이 아닙니다"))
        if (narrationTrackId == null || scene.clip != null) throw refuse(scene, LINKED)
        return scene
    }

    private fun refuse(scene: ProductionScene, reason: String) = UnprocessableRequestException(mapOf("scenes/${scene.seq}" to reason))

    private companion object {
        const val NOT_FINISHED = "지금 제작에 완성본이 없어 장면을 다시 만들 수 없습니다. 1차 확인을 다시 하세요"
        const val LINKED = "앱이 만든 장면이 아니라 연결한 영상을 쓰는 장면입니다. 이 장면의 영상을 바꿔 연결한 뒤 1차 확인을 다시 하세요"
        const val NOT_GENERATING = "이 환경은 지금 장면 영상을 만들지 않습니다. 이 장면에 영상을 연결한 뒤 1차 확인을 다시 하세요"
    }
}
