package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.audio.application.service.SoundPlanService
import foundry.domainlayer.audio.domain.model.RightsBlockReason
import foundry.domainlayer.audio.domain.model.RightsBlocker
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.service.FinalVideoDecisions
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.FinalVideoDecision
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.domainlayer.publishing.domain.model.FinalVideo
import foundry.domainlayer.render.application.service.FinishedRenders
import foundry.domainlayer.render.domain.model.RenderBlock
import foundry.domainlayer.render.domain.model.renderBlocks
import foundry.domainlayer.render.domain.model.sceneVideos
import foundry.domainlayer.speech.application.service.NarrationCommercialUse
import foundry.domainlayer.speech.application.service.NarrationTimingService
import foundry.domainlayer.speech.domain.model.CommercialBlockReason
import foundry.domainlayer.speech.domain.model.NarrationTimingRejectedException
import foundry.global.error.ApprovalStaleException
import foundry.global.validation.removeHiddenText
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 지금 제작의 완성본, 그것을 승인할 수 없는 이유, 지금 유효한 승인을 찾는다(ADR-095). 사람의 확인을 받는 [FinalReviews] 와 달리 역할에
 * 묶지 않아 완성본을 내보내는 worker 도 부른다. 권한은 보지 않는다.
 */
@Service
class FinalVideos(
    private val productions: Productions,
    private val scripts: ScriptApprovals,
    private val renders: FinishedRenders,
    private val sounds: SoundPlanService,
    private val narrations: NarrationTimingService,
    private val commercialUse: NarrationCommercialUse,
    private val decisions: FinalVideoDecisions,
) {
    /**
     * 콘텐츠의 지금 유효한 최종 영상 승인. 없으면 null. 완성본을 밖으로 보내는 쪽이 접수할 때와 요청을 보내기 직전에 부른다.
     *
     * 승인한 뒤의 상태가 아니거나, 승인한 뒤 대본, 장면 영상, 제작이 묶은 승인, 든 파일이나 소리의 권리가 바뀌었거나, 새 제작이 있으면
     * null 이다. 장면 영상을 풀었다가 같은 파일을 다시 연결하면 해시와 제작은 다시 맞지만 상태가 돌아가 있어 null 이다.
     *
     * 커밋할 때까지 콘텐츠와 주제를 잠그지만 근거의 만료와 권리의 변경은 막지 못하므로 결과를 들고 있지 않는다. 영상과 소리의 기한은 지금을
     * 기준으로 본다. 예약한 시각까지 유효한지는 공개하는 쪽이 본다. 권한과 보관은 보지 않는다. 작업 행도 잠그는 트랜잭션은 이것을 먼저
     * 부른다. 접수는 콘텐츠, 주제, 작업 순서로 잠근다.
     *
     * `READ COMMITTED` 트랜잭션에서만 부른다. 스냅샷을 고정한 트랜잭션은 잠근 뒤에도 방금 거둔 승인을 유효한 것으로 읽어 예외로 막는다.
     * @throws foundry.global.error.ResourceNotFoundException 이 채널의 콘텐츠가 아니다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun findEffective(channelId: UUID, contentId: UUID): FinalVideoDecision? {
        val content = decisions.lockApproved(channelId, contentId) ?: return null
        // 주제의 잠금을 기다리는 동안 영상이나 소리의 기한이 지나거나 권리 기록이 바뀔 수 있어 모두 잠근 뒤에 읽는다
        productions.lock(channelId, contentId)
        val video = find(content) ?: return null
        val approval = decisions.findLatest(channelId, video.render.id) ?: return null
        return approval.takeIf {
            it.decision == ApprovalDecision.APPROVE && it.subjectHash == video.subjectHash &&
                productions.findStop(video.production) == null && findProblems(video, content.state).isEmpty()
        }
    }

    /** 지금 제작의 완성본. 아직 없거나 그 뒤에 대본을 고쳤으면 null. */
    fun find(content: Content): FinalVideo? {
        val production = productions.findCurrent(content.channelId, content.id) ?: return null
        val revision = content.currentRevision?.takeIf { it.id == production.revisionId } ?: return null
        val render = renders.find(production) ?: return null
        // 소리는 합성할 때 쓴 계획으로 본다. 대본의 마지막 계획으로 보면 다시 만들지 않은 완성본이 통과한다
        val sounds = render.soundPlan?.id?.let { sounds.checkPublishable(render.channelId, it) }
        return FinalVideo(render, production, revision, sounds, renders.findFiles(render))
    }

    /**
     * 완성본 자체 때문에 승인할 수 없는 이유. 접수가 거절할 때 쓴다. 제작이 지금도 유효한지는 부르는 쪽이 [Productions.findStop] 으로
     * 먼저 본다. 권리는 완성한 뒤에도 바뀌므로 결과를 저장해 두지 않고 쓸 때마다 부른다. 할 일은 [state] 마다 다르다.
     */
    fun findProblems(video: FinalVideo, state: ContentState): List<RenderBlock> {
        val scenes = productions.findScenes(video.production)
        val voices = findVoices(video.production, scenes, state)
        val sounds = video.sounds?.blockers.orEmpty()
        val videos = sceneVideos(scenes, productions.findGeneratedVideos(video.production), voices.narrated)
        val reported = voices.reported + sounds.map { it.assetId }
        val files = renderBlocks(video.render, videos, video.contents, voices.assetIds, reported, state)
        val problems = voices.problems + sounds.map { RenderBlock(sceneNo = null, it.reason(state)) } + files
        // 완성본 전체의 문제가 앞이고 나머지는 장면 순서다
        return problems.sortedBy { it.sceneNo ?: 0 }
    }

    /** [findProblems] 와 제작이 더 유효하지 않은 이유. 잠그지 않아 읽은 뒤에 바뀔 수 있으므로 보여 줄 때 쓴다. */
    fun findAllProblems(video: FinalVideo, state: ContentState): List<RenderBlock> {
        val ended = when (productions.peekStop(video.production)) {
            ProductionStop.PRODUCTION_SUPERSEDED -> ended(state)
            // 대본 승인이 끝난 것이다. 어떤 음성인지 모른다는 이유가 같은 말을 한다
            ProductionStop.APPROVAL_STALE, null -> null
        }
        return (listOfNotNull(ended) + findProblems(video, state)).distinct()
    }

    /**
     * 제작이 더 유효하지 않은 이유. 대본 승인은 유효하므로 승인한 뒤에는 대본을 다시 승인해 돌아갈 수 없다. 그 앞에서는 1차 확인이 바로
     * 새 제작을 만든다.
     */
    private fun ended(state: ContentState) = RenderBlock(
        sceneNo = null,
        "이 완성본을 만들 때 확인한 주제나 근거, 장면 영상, 음성이 바뀌었거나 그 승인이 끝났습니다. 주제와 근거를 확인해 필요하면 다시 승인" + when (state) {
            ContentState.APPROVED -> "하고, $RELINK"
            else -> "한 뒤 1차 확인을 다시 하세요"
        },
    )

    /** 다시 합성하면 그때 쓸 수 있는 소리만 고른다. 업로드를 시작한 뒤의 할 일은 그 단계를 만들 때 정한다. */
    private fun RightsBlocker.reason(state: ContentState): String {
        val sound = "완성본에 넣은 소리 '${title.removeHiddenText()}'"
        val (problem, remedy) = when (reason) {
            RightsBlockReason.UNCONFIRMED -> "${sound}의 이용 권리를 아직 확인하지 않았습니다" to "권리를 확인하면 이 완성본을 승인할 수 있습니다. "
            RightsBlockReason.EXPIRED -> "${sound}의 이용 기한이 지났습니다" to "권리를 다시 확인하면 이 완성본을 승인할 수 있습니다. "
            RightsBlockReason.NOT_PUBLISHABLE -> "${sound}에 공개할 수 없다는 기록이 있습니다" to ""
        }
        return "$problem. " + when (state) {
            ContentState.REVIEW_REQUIRED -> "${remedy}이 소리를 빼려면 반려한 뒤 1차 확인을 다시 하세요"
            // 권리를 다시 확인해도 앞의 승인은 살아나지 않는다
            ContentState.APPROVED -> "완성본을 새로 만들도록 $RELINK"
            else -> "이 소리를 빼고 완성본을 새로 만들도록 1차 확인을 다시 하세요"
        }
    }

    /**
     * 완성본에 넣은 앱 음성. [assetIds] 는 들어 있어야 할 파일 모두이고 장면 영상의 목소리를 쓰면 비어 있다. 어떤 음성인지 모르면 null.
     * [reported] 는 [problems] 에 이유가 있는 파일이다. [narrated] 가 false 면 장면 영상의 목소리를 써서 앱이 만든 장면 영상이 들지 않았다.
     * 모르면 true 로 둔다. 만든 영상이 든 완성본을 영상이 바뀐 것으로 잘못 알리지 않는다.
     */
    private class Voices(
        val problems: List<RenderBlock>, val assetIds: Set<UUID>?, val reported: Set<UUID> = emptySet(), val narrated: Boolean = true,
    )

    /** 음성 방식을 모르면 막는다. 대본을 다시 승인하면 1차 확인을 할 수 있는 상태로 돌아가므로 최종 영상을 승인한 뒤에도 할 일이 같다. */
    private fun findVoices(production: Production, scenes: List<ProductionScene>, state: ContentState): Voices {
        val script = scripts.findEffective(production.channelId, production.revisionId)?.takeIf { it.id == production.approvals.script }
        return when (script?.productionSettings?.values?.voiceSource) {
            VoiceSource.SCENE_VIDEO -> Voices(emptyList(), emptySet(), narrated = false)
            VoiceSource.APP_SPEECH -> findNarration(production, scenes, state)
            null -> Voices(listOf(RenderBlock(sceneNo = null, UNKNOWN_SCRIPT)), assetIds = null)
        }
    }

    /**
     * 사람이 확인한 줄 계획의 음성을 본다. 그 뒤에 발음 사전을 고쳐도 완성본에는 확인한 음성이 들어 있다. 시각을 다시 계산하는 것은
     * 합성이 넣은 파일과 줄의 장면을 알기 위해서다.
     */
    private fun findNarration(production: Production, scenes: List<ProductionScene>, state: ContentState): Voices = try {
        val trackId = checkNotNull(productions.findNarrationTrack(production))
        val timing = narrations.time(production.channelId, trackId)
        val lines = timing.captions.associate { caption ->
            val sceneId = timing.scenes.find { caption.cue.startMs in it.startMs until it.endMs }?.sceneId
            caption.cue.seq to (scenes.find { it.id == sceneId }?.seq to caption.voice.assetId)
        }
        val blocks = commercialUse.findBlocks(production.channelId, trackId)
        Voices(
            // 같은 까닭의 줄은 장면마다 한 번만 알린다
            blocks.map { RenderBlock(lines.getValue(it.lineNo).first, it.reason.toReason()) }.distinct(),
            assetIds = timing.voices.map { it.assetId }.toSet(),
            reported = blocks.map { lines.getValue(it.lineNo).second }.toSet(),
        )
    } catch (_: ApprovalStaleException) {
        Voices(listOf(ended(state)), assetIds = null)
    } catch (_: NarrationTimingRejectedException) {
        Voices(listOf(RenderBlock(sceneNo = null, CommercialBlockReason.NO_VOICE.toReason())), assetIds = null)
    }

    /** 지금은 고를 수 있는 실제 음색도, 음성의 권리를 확인하는 기능도 없어 할 일은 음성 방식을 바꾸는 것뿐이다. 생기면 까닭마다 다르게 안내한다. */
    private fun CommercialBlockReason.toReason(): String = when (this) {
        CommercialBlockReason.NO_VOICE -> "앱이 만든 음성을 확인할 수 없습니다"
        CommercialBlockReason.MOCK_VOICE -> "앱이 시험용으로 만든 음성을 썼습니다"
        CommercialBlockReason.NOT_COMMERCIAL_PLAN -> "앱이 만든 음성을 공개하는 영상에 쓸 수 없습니다. 그런 이용이 안 되는 요금제로 만들었습니다"
        CommercialBlockReason.RIGHTS_NOT_CLEARED -> "앱이 만든 음성을 공개해도 된다고 확인하지 않았습니다. 확인하는 기능은 아직 없습니다"
    } + ". 제작 설정에서 장면 영상의 목소리를 쓰도록 바꾸고 대본을 다시 승인한 뒤 1차 확인을 다시 하세요"

    private companion object {
        const val UNKNOWN_SCRIPT = "이 완성본을 만든 대본 승인이 지금은 유효하지 않아 어떤 음성을 썼는지 확인할 수 없습니다. " +
            "근거와 대본의 승인을 먼저 확인한 뒤 1차 확인을 다시 하세요"

        /**
         * 최종 영상을 승인한 콘텐츠를 1차 확인을 할 수 있는 상태로 되돌리는 길. 앱이 만든 장면 영상은 모의뿐이라 승인한 완성본에는 연결한
         * 영상만 있다. 실제로 만들게 되면 연결한 영상이 하나도 없는 완성본의 길을 따로 안내한다.
         */
        const val RELINK = "장면 영상을 풀었다가 다시 연결한 뒤 1차 확인을 다시 하세요"
    }
}
