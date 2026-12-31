package foundry.domainlayer.content.application.service

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.VoiceSource
import org.springframework.stereotype.Service
import java.util.UUID

/** 대본 하나를 만들 때 따를 음성 방식. 장면 영상의 화면과 프롬프트가 같은 답을 쓴다. */
@Service
class RevisionVoiceSource(
    private val approvals: ScriptApprovals,
    private val settings: ProductionSettingsStore,
) {
    /**
     * 유효한 승인이 있으면 승인에 고정한 방식이다. 승인한 뒤 바꾼 설정은 다시 승인할 때까지 따르지 않는다.
     * 승인이 없거나 제작 설정을 적지 않던 때의 승인이면 다음 승인이 고정할 지금 설정의 방식이다. 이런 승인으로는 음성을 계획하지
     * 못하므로, 만들어도 되는지는 이 값으로 정하지 않는다.
     */
    fun find(channelId: UUID, revisionId: UUID): VoiceSource {
        val approved = approvals.findEffective(channelId, revisionId)?.productionSettings?.values
        return (approved ?: checkNotNull(settings.findCurrent(channelId)).values).voiceSource
    }
}
