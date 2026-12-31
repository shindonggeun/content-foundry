package foundry.domainlayer.speech.application.port.out

import foundry.domainlayer.speech.domain.model.NarrationAudio
import java.util.UUID

/** 만들어 둔 줄 음성과, 시간을 맞출 때 견줄 승인한 장면 길이를 읽는다. */
interface NarrationAudioReader {
    /** `lineKey` 마다 저장된 줄 음성. 이 채널에 없는 키는 빠진다. */
    fun findAudios(channelId: UUID, lineKeys: Set<String>): Map<String, NarrationAudio>

    /** 장면 ID 와 승인한 길이(ms)를 장면 순서대로. */
    fun findSceneDurations(channelId: UUID, revisionId: UUID): Map<UUID, Int>
}
