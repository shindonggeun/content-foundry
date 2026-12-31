package foundry.domainlayer.render.application.service

import foundry.domainlayer.audio.domain.model.SoundPlan
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.domain.model.FinalScene
import foundry.domainlayer.render.domain.model.FinalTimeline
import foundry.domainlayer.render.domain.model.RenderInput
import foundry.domainlayer.render.domain.model.timelineWithClipVoices
import org.springframework.stereotype.Service
import java.util.UUID

/** 제작의 장면과 연결한 영상으로 완성본의 배치를 만든다. 접수와 합성이 같은 계산을 쓰므로 역할에 묶지 않는다. */
@Service
class ProductionTimelines(private val inputs: RenderInputReader) {
    /**
     * 연결한 영상이 그 사이 지워졌거나 확정되지 않았으면 영상이 없는 장면으로 본다.
     * @throws foundry.domainlayer.render.domain.model.TimelineRejectedException 이 재료로는 완성본을 만들 수 없다
     */
    fun build(channelId: UUID, scenes: List<ProductionScene>, captionPresetId: String): FinalTimeline {
        val clips = scenes.mapNotNull { it.clip?.assetId }.distinct()
        val files = if (clips.isEmpty()) emptyMap() else inputs.find(channelId, clips).associateBy { it.assetId }
        return timelineWithClipVoices(
            scenes.map {
                FinalScene(
                    it.id, it.approvedMs, it.caption, it.narration,
                    visual = files[it.clip?.assetId], voiceChecked = it.clip?.voiceChecked == true,
                )
            },
            captionPresetId,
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
