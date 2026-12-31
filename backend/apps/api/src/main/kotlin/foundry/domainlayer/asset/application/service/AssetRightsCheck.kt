package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetRightsStore
import foundry.domainlayer.asset.domain.model.AssetRightsReport
import foundry.domainlayer.asset.domain.model.checkAssetRights
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/** 최종 승인과 공개 직전에 가져온 영상의 권리를 본다. 승인은 API 가, 공개는 worker 가 하므로 역할에 묶지 않는다. */
@Service
class AssetRightsCheck(private val rights: AssetRightsStore) {
    /**
     * 사람이 확인한 기록만 본다. `assets.rights_status` 는 만료를 모르고 완성본은 입력의 값을 물려받으므로 쓰지 않는다. 기록이 없는
     * 파일은 다른 채널의 파일이나 없는 파일이어도 `UNCONFIRMED` 로 막는다. [at] 은 공개할 시각이고 비웠거나 이미 지났으면 지금이다.
     *
     * 잠그지 않아 읽은 직후에 거두거나 만료될 수 있다. 외부로 보내기 직전에 다시 부른다. 권한은 부르는 쪽이 확인한다.
     */
    fun check(channelId: UUID, assetIds: List<UUID>, at: Instant? = null): AssetRightsReport =
        checkAssetRights(assetIds, rights.findLatest(channelId, assetIds.toSet(), at))
}
