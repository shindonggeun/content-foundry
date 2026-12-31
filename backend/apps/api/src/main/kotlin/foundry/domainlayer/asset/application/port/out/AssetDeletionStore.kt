package foundry.domainlayer.asset.application.port.out

import foundry.domainlayer.storage.domain.model.FinalKey
import java.time.Duration
import java.util.UUID

data class AssetPurge(val assetId: UUID, val channelId: UUID, val key: FinalKey)

interface AssetDeletionStore {
    /** 사용처와 함께 잠근 수동 업로드를 제거하고 저장소 정리를 접수한다. */
    fun removeReady(channelId: UUID, assetId: UUID, grace: Duration): Boolean

    fun due(limit: Int): List<AssetPurge>
    fun markPurged(assetId: UUID)
    fun deferPurge(assetId: UUID, delay: Duration)
}
