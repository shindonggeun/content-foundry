package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.speech.application.port.out.PronunciationDictionaryStore
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.PronunciationDictionaryVersion
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class PronunciationDictionaryService(
    private val access: ChannelAccess,
    private val dictionaries: PronunciationDictionaryStore,
    private val audit: AuditStore,
) {
    /** 저장한 적이 없으면 null. */
    fun get(actor: Actor, channelId: UUID): PronunciationDictionaryVersion? {
        access.require(actor, channelId, ChannelAction.VIEW)
        return dictionaries.findLatest(channelId)
    }

    /**
     * 전체를 새 버전으로 저장한다. 현재 값과 같으면 아무것도 쓰지 않는다. 저장한 적이 없는데 빈 사전을 보낸 것도 같아 null 이다.
     * 저장한 줄 계획과 음성, 작업은 바뀌지 않고 다음 줄 계획부터 쓴다.
     *
     * @param expectedVersion 고치기 전에 읽은 버전. 저장한 적이 없으면 0
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 다른 저장이 끝났다
     */
    @Transactional
    fun save(
        actor: Actor,
        channelId: UUID,
        expectedVersion: Int,
        dictionary: PronunciationDictionary,
        traceId: String,
    ): PronunciationDictionaryVersion? {
        access.require(actor, channelId, ChannelAction.MANAGE_SETTINGS)
        val current = dictionaries.findLatest(channelId)
        if ((current?.version ?: 0) != expectedVersion) throw VersionConflictException()
        // 저장된 항목이 규칙에 어긋나도 새 버전으로 고칠 수 있게 검사하지 않은 값과 비교한다
        if (current?.entries.orEmpty() == dictionary.entries) return current
        // 위에서 읽은 뒤 다른 요청이 먼저 저장했으면 여기서 진다
        val saved = dictionaries.insert(channelId, expectedVersion + 1, dictionary, actor.userId, traceId)
            ?: throw VersionConflictException()
        audit.record(
            AuditEvent(
                actor.userId, channelId, "PRONUNCIATION_DICTIONARY_CHANGED", "PRONUNCIATION_DICTIONARY", channelId, traceId,
            ),
        )
        return saved
    }
}
