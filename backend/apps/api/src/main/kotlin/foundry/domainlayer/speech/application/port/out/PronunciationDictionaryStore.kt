package foundry.domainlayer.speech.application.port.out

import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.PronunciationDictionaryVersion
import java.util.UUID

/** 채널별 발음 사전. 버전은 지우거나 바꾸지 않는다. */
interface PronunciationDictionaryStore {
    /** 가장 큰 버전. 저장한 적이 없으면 null. */
    fun findLatest(channelId: UUID): PronunciationDictionaryVersion?

    /** [version] 이 이미 있으면 쓰지 않고 null. */
    fun insert(
        channelId: UUID, version: Int, dictionary: PronunciationDictionary, createdBy: UUID, traceId: String,
    ): PronunciationDictionaryVersion?
}
