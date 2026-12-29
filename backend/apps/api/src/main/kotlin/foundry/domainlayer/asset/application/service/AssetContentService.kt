package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.asset.domain.model.AssetStatus
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.global.error.ResourceNotFoundException
import foundry.global.io.DeadlineInputStream
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import java.io.InputStream
import java.util.UUID

/** 멤버십 확인이 조회 권한 확인을 겸한다. 모든 멤버가 볼 수 있다. */
@Service
@Profile("api")
class AssetContentService(
    private val assets: AssetStore,
    private val storage: ObjectStorage,
    private val limits: TransferLimits,
) {
    fun get(actor: Actor, assetId: UUID): Asset =
        assets.findByMember(assetId, actor.userId) ?: throw ResourceNotFoundException()

    /** 내용을 볼 수 있는 파일. 확정하지 않은 파일은 없는 것과 같다. */
    fun findReadable(actor: Actor, assetId: UUID): Asset {
        val asset = get(actor, assetId)
        if (asset.status != AssetStatus.READY) throw ResourceNotFoundException()
        if (!storage.enabled) throw StorageUnavailableException("저장소가 설정되지 않았습니다")
        return asset
    }

    /** 전송이 끝날 때까지 한도 하나를 잡는다. DB 연결은 잡지 않는다. */
    fun read(asset: Asset, range: ByteRange?, send: (InputStream) -> Unit) =
        limits.download {
            storage.open(asset.objectKey, range).use { send(DeadlineInputStream(it, limits.downloadTime)) }
        }
}
