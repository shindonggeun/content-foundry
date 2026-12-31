package foundry.domainlayer.speech.application.service

import foundry.domainlayer.speech.application.port.out.PronunciationDictionaryStore
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.PronunciationDictionaryVersion
import foundry.domainlayer.speech.domain.model.PronunciationEntry
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 한 버전에 담는 가장 많은 항목. DB 의 `pronunciation_dictionaries_entries`(V32) 와 같다. */
private const val MAX_ENTRIES = 500

/**
 * 채널의 발음 사전을 버전으로 저장하고 읽는다.
 *
 * 서버 안에서만 부른다. 채널 권한을 확인하지 않고 감사 기록도 남기지 않으므로 HTTP 에 바로 연결하지 않는다.
 * 편집 API 를 만들 때 권한, 감사, 입력 오류의 응답을 그 API 의 계약과 함께 더한다(#51).
 */
@Service
class PronunciationDictionaryService(private val dictionaries: PronunciationDictionaryStore) {
    fun findLatest(channelId: UUID): PronunciationDictionaryVersion? = dictionaries.findLatest(channelId)

    fun find(channelId: UUID, version: Int): PronunciationDictionaryVersion? = dictionaries.find(channelId, version)

    /**
     * [entries] 전체를 새 버전으로 저장한다. 현재 값과 같아도 새 버전이다.
     *
     * @param expectedVersion 고치기 전에 읽은 버전. 저장한 적이 없으면 0
     * @throws IllegalArgumentException 항목이 너무 많거나 [PronunciationDictionary] 의 규칙에 맞지 않는다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 다른 저장이 끝났다
     */
    @Transactional
    fun save(
        channelId: UUID, expectedVersion: Int, entries: List<PronunciationEntry>, createdBy: UUID, traceId: String,
    ): PronunciationDictionaryVersion {
        require(entries.size <= MAX_ENTRIES) { "발음 사전은 ${MAX_ENTRIES}개까지 저장합니다" }
        val dictionary = PronunciationDictionary.of(entries)
        // 저장한 항목이 규칙에 어긋나도 새 버전으로 고칠 수 있게 번호만 읽는다
        if (dictionaries.latestVersion(channelId) != expectedVersion) throw VersionConflictException()
        val version = expectedVersion + 1
        // 위에서 읽은 뒤 다른 요청이 먼저 저장했으면 여기서 진다
        if (!dictionaries.insert(channelId, version, dictionary, createdBy, traceId)) throw VersionConflictException()
        return PronunciationDictionaryVersion(version, dictionary)
    }
}
