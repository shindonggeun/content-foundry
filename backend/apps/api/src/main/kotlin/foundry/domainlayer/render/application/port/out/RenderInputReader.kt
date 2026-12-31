package foundry.domainlayer.render.application.port.out

import foundry.domainlayer.render.domain.model.RenderInput
import java.util.UUID

fun interface RenderInputReader {
    /** 같은 채널의 READY 파일만 돌려준다. 없는 ID 는 빠진다. [assetIds] 는 비울 수 없다. */
    fun find(channelId: UUID, assetIds: Collection<UUID>): List<RenderInput>
}
