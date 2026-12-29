package foundry.domainlayer.prompt.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.prompt.application.port.out.WritingStyleStore
import foundry.domainlayer.prompt.domain.model.WritingStyle
import foundry.domainlayer.prompt.domain.model.WritingStyleValues
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class WritingStyleService(
    private val access: ChannelAccess,
    private val styles: WritingStyleStore,
    private val audit: AuditStore,
) {
    /** 저장한 적이 없으면 null. 채널의 말투를 지어내지 않으려고 기본값을 두지 않는다. */
    fun get(actor: Actor, channelId: UUID): WritingStyle? {
        access.require(actor, channelId, ChannelAction.VIEW)
        return styles.findCurrent(channelId)
    }

    /**
     * 새 버전을 저장한다. 현재 값과 같으면 아무것도 쓰지 않는다. 처음 저장할 때 [expectedVersion] 은 0 이다.
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 다른 저장이 끝났다
     */
    @Transactional
    fun save(
        actor: Actor,
        channelId: UUID,
        expectedVersion: Int,
        values: WritingStyleValues,
        traceId: String,
    ): WritingStyle {
        access.require(actor, channelId, ChannelAction.MANAGE_SETTINGS)
        val current = styles.findCurrent(channelId)
        if ((current?.version ?: 0) != expectedVersion) throw VersionConflictException()
        if (current?.values == values) return current
        // 위에서 읽은 뒤 다른 요청이 먼저 저장했으면 여기서 진다
        val saved = styles.insert(channelId, expectedVersion + 1, values, actor.userId) ?: throw VersionConflictException()
        audit.record(AuditEvent(actor.userId, channelId, "WRITING_STYLE_CHANGED", "WRITING_STYLE", channelId, traceId))
        return saved
    }
}
