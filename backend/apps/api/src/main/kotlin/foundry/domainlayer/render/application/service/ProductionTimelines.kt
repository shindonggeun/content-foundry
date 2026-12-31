package foundry.domainlayer.render.application.service

import foundry.domainlayer.audio.domain.model.SoundPlan
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.domain.model.FinalScene
import foundry.domainlayer.render.domain.model.FinalTimeline
import foundry.domainlayer.render.domain.model.RenderInput
import foundry.domainlayer.render.domain.model.TimelineProblem
import foundry.domainlayer.render.domain.model.TimelineProblemCode.NARRATION_UNUSABLE
import foundry.domainlayer.render.domain.model.TimelineRejectedException
import foundry.domainlayer.render.domain.model.sceneVideos
import foundry.domainlayer.render.domain.model.timelineWithClipVoices
import foundry.domainlayer.render.domain.model.timelineWithNarration
import foundry.domainlayer.speech.application.service.NarrationTimingService
import foundry.domainlayer.speech.domain.model.NarrationTiming
import foundry.domainlayer.speech.domain.model.NarrationTimingRejectedException
import org.springframework.stereotype.Service
import java.util.UUID

/** 제작의 장면과 영상으로 완성본의 배치를 만든다. 접수와 합성이 같은 계산을 쓰므로 역할에 묶지 않는다. */
@Service
class ProductionTimelines(private val inputs: RenderInputReader, private val timings: NarrationTimingService) {
    /**
     * 연결한 영상이 그 사이 지워졌거나 확정되지 않았으면 영상이 없는 장면으로 본다.
     * @param narrationTrackId 앱이 만든 음성을 쓰는 제작이면 확인한 줄 계획. null 이면 장면 영상의 목소리를 쓴다
     * @param generated 앱이 만든 장면 영상의 파일 ID. [narrationTrackId] 가 있을 때 영상을 연결하지 않은 장면에만 쓴다. 접수한 뒤에 생겨 접수는
     *   주지 않는다
     * @param maxGeneratedMs 접수만 준다. 영상을 연결하지 않은 장면을 앞으로 만들 때의 최대 길이다. 그 장면은 배치에서 빠지므로 답은 버리고
     *   거절하는지만 본다
     * @throws TimelineRejectedException 이 재료로는 완성본을 만들 수 없다
     * @throws foundry.global.error.ApprovalStaleException 줄 계획의 대본 승인이 지금 유효하지 않다
     */
    fun build(
        channelId: UUID, scenes: List<ProductionScene>, captionPresetId: String, narrationTrackId: UUID?,
        generated: Map<UUID, UUID> = emptyMap(), maxGeneratedMs: Int? = null,
    ): FinalTimeline {
        val videos = sceneVideos(scenes, generated, narrated = narrationTrackId != null)
        val used = videos.mapNotNull { it.assetId }.distinct()
        val files = if (used.isEmpty()) emptyMap() else inputs.find(channelId, used).associateBy { it.assetId }
        val placed = scenes.zip(videos) { scene, video ->
            FinalScene(
                scene.id, scene.approvedMs, scene.caption, scene.narration,
                visual = files[video.assetId], voiceChecked = scene.clip?.voiceChecked == true,
                maxGeneratedMs = maxGeneratedMs.takeIf { scene.clip == null && narrationTrackId != null },
            )
        }
        if (narrationTrackId == null) return timelineWithClipVoices(placed, captionPresetId)
        return timelineWithNarration(placed, time(channelId, narrationTrackId, scenes), captionPresetId)
    }

    /**
     * 거절하면 트랙 전체의 줄 번호를 장면 번호와 그 장면의 몇 번째 자막인지로 바꾼다. speech 는 이유를 문장으로만 주므로 코드는 하나다.
     */
    private fun time(channelId: UUID, trackId: UUID, scenes: List<ProductionScene>): NarrationTiming = try {
        timings.time(channelId, trackId)
    } catch (rejected: NarrationTimingRejectedException) {
        val lines = rejected.track.lines
        throw TimelineRejectedException(
            rejected.problems.map { problem ->
                val line = lines.find { it.lineNo == problem.captionNo }
                    ?: return@map TimelineProblem(null, NARRATION_UNUSABLE, problem.reason)
                val captionNo = lines.filter { it.sceneId == line.sceneId }.indexOf(line) + 1
                TimelineProblem(scenes.find { it.id == line.sceneId }?.seq, NARRATION_UNUSABLE, "자막 $captionNo: ${problem.reason}")
            },
        )
    }

    /** [plan] 이 쓰는 파일. 파일마다 한 번이다. 계획한 트랜잭션에서 읽는다. */
    fun findSounds(channelId: UUID, plan: SoundPlan): List<RenderInput> {
        val sounds = (listOfNotNull(plan.music) + plan.effects).map { it.assetId }.distinct()
        if (sounds.isEmpty()) return emptyList()
        val files = inputs.find(channelId, sounds).associateBy { it.assetId }
        return sounds.map { checkNotNull(files[it]) { "소리 계획의 파일이 없습니다" } }
    }
}
