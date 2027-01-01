package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.application.port.out.ContentAssetReader
import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.AssetPosition
import foundry.domainlayer.asset.domain.model.KindUsage
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import java.util.UUID

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class AssetPage(val items: List<Asset>, val next: AssetPosition?)

/** 채널에 확정한 파일의 목록과 용량. DB 만 읽으므로 저장소가 꺼져 있어도 된다. */
@Service
@Profile("api")
class AssetLibraryService(
    private val access: ChannelAccess,
    private val assets: AssetStore,
    private val contentAssets: ContentAssetReader,
) {
    fun list(
        actor: Actor,
        channelId: UUID,
        kind: AssetKind?,
        rightsStatus: RightsStatus?,
        after: AssetPosition?,
        limit: Int,
        contentId: UUID? = null,
    ): AssetPage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = if (contentId == null) {
            assets.findReady(channelId, kind, rightsStatus, after, limit + 1)
        } else {
            contentAssets.findReadyByContent(channelId, contentId, kind, rightsStatus, after, limit + 1)
        }
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return AssetPage(items, last?.let { AssetPosition(checkNotNull(it.readyAt), it.id) })
    }

    /** 모든 종류를 enum 순서로 준다. 파일이 없는 종류는 0 이다. */
    fun usage(actor: Actor, channelId: UUID): List<KindUsage> {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = assets.usageByKind(channelId).associateBy { it.kind }
        return AssetKind.entries.map { found[it] ?: KindUsage(it, 0, 0) }
    }
}
