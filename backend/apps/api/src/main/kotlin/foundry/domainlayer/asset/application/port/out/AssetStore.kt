package foundry.domainlayer.asset.application.port.out

import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.AssetLocation
import foundry.domainlayer.asset.domain.model.AssetPosition
import foundry.domainlayer.asset.domain.model.KindUsage
import foundry.domainlayer.asset.domain.model.NewAsset
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.storage.domain.model.TempKey
import java.time.Duration
import java.util.UUID

/** 시각은 모두 DB 서버 기준이다. */
interface AssetStore {
    fun insert(asset: NewAsset): Asset

    /** 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(assetId: UUID, userId: UUID): Asset?

    /** 트랜잭션이 끝날 때까지 다른 변경과 삭제를 막고 읽는다. 이 채널의 파일이 아니면 null. */
    fun lock(channelId: UUID, assetId: UUID): Asset?

    /** READY 를 최근에 확정한 것부터 [after] 다음 자리에서 [limit] 개까지. */
    fun findReady(
        channelId: UUID,
        kind: AssetKind?,
        rightsStatus: RightsStatus?,
        after: AssetPosition?,
        limit: Int,
    ): List<Asset>

    /** READY 의 합계. 파일이 없는 종류는 빠진다. */
    fun usageByKind(channelId: UUID): List<KindUsage>

    /** PENDING 이 아니면 아무것도 바꾸지 않고 false. */
    fun attachUpload(assetId: UUID, key: TempKey): Boolean

    /** PENDING 이 아니면 아무것도 바꾸지 않고 false. */
    fun markReady(assetId: UUID): Boolean

    /** 권리 판정을 옮겨 적는다. 판정의 원본은 부르는 쪽에 있고 만료는 반영하지 않는다(ADR-044). */
    fun recordRights(assetId: UUID, status: RightsStatus)

    /** 마감에서 [grace] 가 지난 PENDING 을 EXPIRED 로 바꾸고 그 수를 돌려준다. */
    fun expireOverdue(grace: Duration): Int

    /** 임시 파일이 남았을 수 있는 asset. EXPIRED 와, 확정하고 [grace] 가 지난 READY 를 [limit] 개까지. */
    fun findUnpurged(grace: Duration, limit: Int): List<AssetLocation>

    fun markPurged(assetId: UUID)

    /** 다음 [findUnpurged] 에서 맨 뒤로 보낸다. */
    fun deferPurge(assetId: UUID)
}
