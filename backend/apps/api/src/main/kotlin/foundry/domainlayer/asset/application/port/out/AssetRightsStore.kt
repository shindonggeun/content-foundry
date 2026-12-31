package foundry.domainlayer.asset.application.port.out

import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.asset.domain.model.AssetRights
import foundry.domainlayer.asset.domain.model.NewAssetRights
import java.time.Instant
import java.util.UUID

/** 시각은 모두 DB 서버 기준이다. */
interface AssetRightsStore {
    /**
     * 파일마다 마지막 기록. 기록이 없거나 이 채널의 파일이 아니면 빠진다. [at] 에 만료되는지 보고, 비웠거나 이미 지났으면 지금으로 본다.
     */
    fun findLatest(channelId: UUID, assetIds: Collection<UUID>, at: Instant? = null): Map<UUID, AssetRights>

    /** 이 채널의 확정한 이미지이고 시험용(MOCK) 이 아니면 true. 트랜잭션이 끝날 때까지 지울 수 없게 잠근다. */
    fun isEvidence(channelId: UUID, assetId: UUID): Boolean

    /**
     * [last] 다음 기록을 넣고, 파일의 권리 상태를 그 기록에 맞춘다. [asset] 은 [AssetStore.lock] 으로, [last] 는 그 뒤에 읽은
     * 것이어야 한다. 이미 지난 만료 시각이면 아무것도 쓰지 않고 null.
     */
    fun append(asset: Asset, last: AssetRights?, rights: NewAssetRights, actorId: UUID): AssetRights?
}
