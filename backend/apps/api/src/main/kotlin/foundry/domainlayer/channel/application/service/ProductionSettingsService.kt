package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class ProductionSettingsService(
    private val access: ChannelAccess,
    private val settings: ProductionSettingsStore,
    private val audit: AuditStore,
) {
    fun get(actor: Actor, channelId: UUID): ProductionSettings {
        access.require(actor, channelId, ChannelAction.VIEW)
        return checkNotNull(settings.findCurrent(channelId))
    }

    /**
     * 새 버전을 저장한다. 현재 값과 같으면 아무것도 쓰지 않는다. 다시 저장했다고 버전이 오르지 않게 한다.
     * [values] 에 고른 음성 방식이 없으면 보내지 않은 것으로 보고 저장된 것을 유지한다.
     * @throws UnprocessableRequestException 저장할 수 없는 값이다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 다른 저장이 끝났다
     */
    @Transactional
    fun save(
        actor: Actor,
        channelId: UUID,
        expectedVersion: Int,
        values: ProductionSettingsValues,
        traceId: String,
        preserveVideoTool: Boolean = false,
    ): ProductionSettings {
        access.require(actor, channelId, ChannelAction.MANAGE_SETTINGS)
        values.problems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
        val current = checkNotNull(settings.findCurrent(channelId))
        if (current.version != expectedVersion) throw VersionConflictException()
        // 이전 클라이언트는 영상 도구를 보내지 않는다. 같은 버전에서 읽은 선택을 유지한다.
        val saved = current.values
        val next = values.copy(
            defaultVideoTool = if (preserveVideoTool) saved.defaultVideoTool else values.defaultVideoTool,
            chosenVoiceSource = values.chosenVoiceSource ?: saved.chosenVoiceSource,
        )
        // 고른 적 없는 채널에 지금 쓰는 방식을 보내도 새로 고른 것이다. 적지 않으면 나중에 음색을 고를 때 방식이 말없이 바뀐다
        if (next == saved) return current
        val version = expectedVersion + 1
        // 위에서 읽은 뒤 다른 요청이 먼저 저장했으면 여기서 진다
        if (!settings.insert(channelId, version, next, actor.userId)) throw VersionConflictException()
        audit.record(
            AuditEvent(actor.userId, channelId, "PRODUCTION_SETTINGS_CHANGED", "PRODUCTION_SETTINGS", channelId, traceId),
        )
        return checkNotNull(settings.find(channelId, version))
    }
}
