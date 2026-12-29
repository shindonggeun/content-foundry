package foundry.domainlayer.channel.application.port.out

import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import java.util.UUID

/** 버전은 지우거나 바꾸지 않는다. 제작은 승인할 때의 버전을 적어 두고 [find] 로 읽는다. */
interface ProductionSettingsStore {
    /** 가장 큰 버전. 모든 채널에 version 1 이 있으므로 채널이 없을 때만 null 이다. */
    fun findCurrent(channelId: UUID): ProductionSettings?

    fun find(channelId: UUID, version: Int): ProductionSettings?

    /** 현재 버전에 소재를 찾는 시각이 있는 모든 채널의 것. */
    fun findWithDiscoveryTime(): List<ProductionSettings>

    /** [version] 이 이미 있으면 쓰지 않고 false. */
    fun insert(channelId: UUID, version: Int, values: ProductionSettingsValues, actorId: UUID): Boolean
}
