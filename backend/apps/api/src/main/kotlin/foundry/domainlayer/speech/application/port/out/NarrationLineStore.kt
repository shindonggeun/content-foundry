package foundry.domainlayer.speech.application.port.out

import foundry.domainlayer.speech.domain.model.NarrationRecording
import foundry.domainlayer.speech.domain.model.SpeechVoice
import java.util.UUID

/** 한 번 만든 줄 음성. 넣은 뒤에는 바뀌지 않는다. */
interface NarrationLineStore {
    /** 이 채널에 없는 키면 null. 키만 보므로 음색과 문구가 같은지는 부르는 쪽이 확인한다. */
    fun find(channelId: UUID, lineKey: String): NarrationRecording?

    /**
     * 파일의 READY 행을 넣은 트랜잭션에서 부른다. 키는 [voice] 와 읽는 문구에서 계산한다.
     * 키나 파일이 이미 있으면 DB 예외다.
     */
    fun insert(channelId: UUID, voice: SpeechVoice, recording: NarrationRecording)
}
