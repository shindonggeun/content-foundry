package foundry.domainlayer.render.application.service

import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.audio.application.service.SoundPlanService
import foundry.domainlayer.audio.domain.model.SoundPlan
import foundry.domainlayer.audio.domain.model.SoundPlanRequest
import foundry.domainlayer.audio.domain.model.quieter
import foundry.domainlayer.content.application.service.RenderingContent
import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobProblem
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.notification.application.service.NotificationRequests
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.domainlayer.render.application.port.out.RenderStore
import foundry.domainlayer.render.domain.model.FinalTimeline
import foundry.domainlayer.render.domain.model.MusicUse
import foundry.domainlayer.render.domain.model.RenderInput
import foundry.domainlayer.render.domain.model.RenderProblemCode
import foundry.domainlayer.render.domain.model.RenderRejectedException
import foundry.domainlayer.render.domain.model.RenderRequest
import foundry.domainlayer.render.domain.model.TimelineRejectedException
import foundry.global.error.ApprovalStaleException
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionOperations

/**
 * 완성본의 자리를 가르는 접두어. 화면이나 소리, 완성본의 검사를 바꿔 배포할 때 올린다. 그러지 않으면 앞 실행이 저장만 하고 멈춘 영상을
 * 새 검사가 거절해 그 제작을 끝낼 수 없다.
 */
private const val RENDER_KEY_VERSION = "final-v2"

/**
 * 접수한 제작 하나를 완성본으로 만든다. 멈춘 지점마다의 동작은 `docs/first-approval-production-plan.md` 에 있다.
 *
 * 렌더는 트랜잭션 밖에서 하고, 시작할 때, 소리를 계획할 때, 저장할 때 제작이 지금도 유효한지 본다. 모두 콘텐츠를 작업보다 먼저 잠근다.
 * 새 접수가 콘텐츠를 잠근 채 이 작업을 취소하므로 거꾸로 잠그면 교착한다.
 */
class FinalRenderHandler(
    private val productions: Productions,
    private val timelines: ProductionTimelines,
    private val sounds: SoundPlanService,
    private val videos: VideoRenders,
    private val renders: RenderStore,
    private val contents: RenderingContent,
    private val jobs: JobStore,
    private val completion: JobCompletion,
    private val notifications: NotificationRequests,
    private val transactions: TransactionOperations,
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)
    override val type = JobType.RENDER_FINAL

    override fun run(job: AcceptedJob, lease: Lease) {
        val target = RenderJob.parse(job.input) ?: throw PermanentJobException("RENDER_PRODUCTION_INVALID")
        val production = productions.find(job.channelId, target.productionId)
            ?: throw PermanentJobException("RENDER_PRODUCTION_INVALID")
        // 완성본을 적고 작업을 끝내기 전에 멈췄다. 그 뒤에 승인이 바뀌었어도 만든 것은 만든 것이다
        if (renders.exists(production)) return
        val timeline = start(job, target, production) ?: return
        val (stored, music) = videos.prepare(production.channelId, timeline.toJson()) { draft ->
            compose(draft, production, timeline) { plan(job, target, production, it) }
        } ?: return
        if (lease.lost) return
        save(job, target, production, stored, music)
    }

    /** 확인한 그 영상으로 배치를 만들도록 판정과 같은 트랜잭션에서 읽는다. lease 를 잃었으면 null. */
    private fun start(job: AcceptedJob, target: RenderJob, production: Production): FinalTimeline? = whileValid(job, target, production) {
        if (!contents.start(production.channelId, production.contentId)) superseded()
        val captionPreset = productions.findCaptionPreset(production) ?: throw PermanentJobException(ProductionStop.APPROVAL_STALE.name)
        try {
            timelines.build(
                production.channelId, productions.findScenes(production), captionPreset, productions.findNarrationTrack(production),
                productions.findGeneratedVideos(production),
            )
        } catch (rejected: TimelineRejectedException) {
            // 이유에는 대본의 문구가 섞일 수 있다
            log.warn("완성본을 합성할 수 없는 제작입니다 productionId={} scenes={}", production.id, rejected.problems.map { it.sceneNo })
            throw PermanentJobException("TIMELINE_REJECTED", rejected, rejected.problems.map { JobProblem(it.code.name, it.sceneNo) })
        } catch (stale: ApprovalStaleException) {
            throw PermanentJobException(ProductionStop.APPROVAL_STALE.name, stale)
        }
    }

    /**
     * 목소리를 재서 음악과 효과음을 계획하고 렌더한다. 음악이 목소리를 가리면 한 번 낮추고, 그래도 가리면 음악을 뺀다.
     * 소리 때문에 다른 이유로 거절되면 소리 없이 만든다.
     * 최대 음량을 뺀 나머지는 인코딩하기 전에 알 수 있어 다시 하는 비용이 작다. [plan] 이 null 이면 여기서도 null.
     */
    private fun compose(
        draft: VideoRenders.Draft, production: Production, timeline: FinalTimeline, plan: (SoundPlanRequest) -> PlannedSounds?,
    ): Pair<StoredRender, MusicUse>? {
        val voiceLufs = draft.measureVoices()
        var request = SoundPlanRequest(
            mood = null, timeline.durationMs, voiceLufs,
            transitionStartsMs = timeline.scenes.drop(1).map { it.startMs }, emphasisStartsMs = emptyList(),
        )
        while (true) {
            val planned = plan(request) ?: return null
            val music = planned.plan.music
            val render = RenderRequest(
                production.channelId, "$RENDER_KEY_VERSION:${production.id}",
                timeline.withSounds(planned.files).toJson(), planned.plan.toJson(),
            )
            try {
                return draft.render(render, planned.files) to when {
                    music != null -> MusicUse.INCLUDED
                    request.narrationLufs != null -> MusicUse.NO_USABLE_TRACK
                    voiceLufs != null -> MusicUse.UNDER_VOICE
                    else -> MusicUse.VOICE_NOT_MEASURED
                }
            } catch (rejected: RenderRejectedException) {
                val fault = if (planned.files.isEmpty()) null else rejected.soundFault()
                if (fault != null) {
                    log.warn("소리를 빼고 다시 만듭니다 productionId={} soundPlanId={} cause={}", production.id, planned.plan.id, fault)
                    val voicesOnly = RenderRequest(production.channelId, render.renderKey, timeline.toJson())
                    return draft.render(voicesOnly) to fault
                }
                if (music == null || rejected.problems.any { it.code != RenderProblemCode.VOICE_UNDER_MUSIC }) throw rejected
                // 낮춘 적이 있으면 더 낮추지 않는다
                request = if (request.narrationLufs != voiceLufs) request.copy(narrationLufs = null)
                else request.quieter(music, rejected.shortLu())
                log.warn("음악이 목소리를 가려 다시 계획합니다 productionId={} narrationLufs={}", production.id, request.narrationLufs)
            }
        }
    }

    /**
     * 소리를 빼면 풀릴 수 있는 거절이면 그 이유. 영상과 음성은 목소리를 잴 때 같은 검사를 통과했으므로, 장면을 모르는 파일은 소리다.
     * 최대 음량은 목소리만의 문제일 수도 있고, 그러면 소리 없이 만들 때 다시 거절된다.
     */
    private fun RenderRejectedException.soundFault(): MusicUse? = when (problems.singleOrNull()?.takeIf { it.sceneNo == null }?.code) {
        RenderProblemCode.INPUT_FILE_UNUSABLE -> MusicUse.SOUND_FILE_UNUSABLE
        RenderProblemCode.PEAK_TOO_HIGH -> MusicUse.PEAK_TOO_HIGH
        else -> null
    }

    /** 가장 많이 모자란 크기. 재지 못한 목소리가 있으면 null. */
    private fun RenderRejectedException.shortLu(): Double? = problems.map { it.shortLu ?: return null }.max()

    /** lease 를 잃었으면 적지 않고 null. */
    private fun plan(job: AcceptedJob, target: RenderJob, production: Production, request: SoundPlanRequest): PlannedSounds? =
        whileValid(job, target, production) {
            if (!contents.start(production.channelId, production.contentId)) superseded()
            val plan = sounds.plan(
                production.channelId, production.contentId, production.revisionId, request, productions.findConfirmer(production), job.traceId,
            )
            val files = timelines.findSounds(production.channelId, plan)
            // 고르는 사이에 철회됐다. 되돌리고 다시 고른다
            if (files.any { it.rightsStatus != RightsStatus.CLEARED }) throw RetryableJobException("SOUND_RIGHTS_CHANGED")
            PlannedSounds(plan, files)
        }

    private class PlannedSounds(val plan: SoundPlan, val files: List<RenderInput>)

    private fun save(job: AcceptedJob, target: RenderJob, production: Production, stored: StoredRender, music: MusicUse) {
        try {
            whileValid(job, target, production) {
                if (!contents.finish(production.channelId, production.contentId)) superseded()
                videos.record(stored)
                renders.insert(production, job.id, stored.assetId, stored.video.timelineSha256, stored.video.recordJson, music)
                // 완성본은 제작마다 하나라 알림도 하나다
                notifications.request(
                    production.channelId, NotificationKind.SECOND_REVIEW_READY, SubjectType.CONTENT, production.contentId, job.traceId,
                )
            } ?: return
        } catch (failure: RuntimeException) {
            if (failure is PermanentJobException) throw failure
            // 커밋하고 응답만 잃었을 수 있다. 적히지 않았으면 다음 실행이 저장한 파일을 다시 만들지 않고 쓴다
            if (!isSaved(production)) throw RetryableJobException("RENDER_NOT_SAVED", cause = failure)
        }
        log.info("완성본을 저장했습니다 productionId={} assetId={} music={}", production.id, stored.assetId, music)
    }

    private fun isSaved(production: Production): Boolean = try {
        renders.exists(production)
    } catch (_: RuntimeException) {
        false
    }

    /**
     * 제작이 유효하고 lease 를 아직 가졌을 때만 [write] 를 커밋한다. 콘텐츠와 작업을 커밋까지 잠그므로 그 사이 새 결정, 편집,
     * 취소, 회수가 끼어들지 못한다. lease 를 잃었으면 아무것도 쓰지 않고 null.
     *
     * 실패한 작업을 다시 접수한 뒤 그 작업을 재시도하면 한 제작에 둘이 진행한다. 다음 차례가 있으면 이 작업은 물러난다.
     */
    private fun <T : Any> whileValid(job: AcceptedJob, target: RenderJob, production: Production, write: () -> T): T? {
        // 종료 중이면 lease 는 남아 있지만 실행기가 결과를 버린다
        if (Thread.currentThread().isInterrupted) return null
        return transactions.execute { transaction ->
            val stop = productions.findStop(production)
            if (!completion.heartbeat(job)) {
                transaction.setRollbackOnly()
                return@execute null
            }
            if (stop != null) throw PermanentJobException(stop.name)
            if (jobs.find(job.channelId, target.next.id) != null) superseded()
            write()
        }
    }

    /** 승인은 그대로지만 영상을 바꿨다가 되돌린 것처럼 콘텐츠가 앞 단계로 돌아갔다. 다시 확인해야 진행한다. */
    private fun superseded(): Nothing = throw PermanentJobException(ProductionStop.PRODUCTION_SUPERSEDED.name)
}
