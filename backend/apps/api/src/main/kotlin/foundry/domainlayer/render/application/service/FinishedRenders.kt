package foundry.domainlayer.render.application.service

import foundry.domainlayer.asset.application.service.AssetRightsCheck
import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.render.application.port.out.FinishedRenderReader
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.domain.model.FinishedRender
import foundry.domainlayer.render.domain.model.RenderFiles
import org.springframework.stereotype.Service
import java.util.UUID

/** 사람이 확인할 완성본. 제작이 지금도 유효한지는 보지 않는다. */
@Service
class FinishedRenders(
    private val renders: FinishedRenderReader, private val inputs: RenderInputReader, private val rights: AssetRightsCheck,
) {
    /** 아직 완성하지 않았으면 null. */
    fun find(production: Production): FinishedRender? = renders.find(production)

    /** 완성본이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(renderId: UUID, userId: UUID): FinishedRender? = renders.findByMember(renderId, userId)

    /**
     * 완성본에 든 파일과 그 영상의 권리 기록. 승인할 수 없는 이유([foundry.domainlayer.render.domain.model.renderBlocks])와 승인이 묶을
     * 기록을 같은 값으로 정하도록 한 번에 읽는다. 권리는 바뀔 수 있으므로 결과를 저장해 두지 않고 쓸 때마다 부른다.
     *
     * 영상은 출처를 가리지 않고 모두 묻는다. 기록할 수 없는 영상도 막히게 한다. 물은 순서는 렌더 기록의 순서다.
     */
    fun findFiles(render: FinishedRender): RenderFiles {
        val ids = render.inputIds.orEmpty()
        val files = if (ids.isEmpty()) emptyList() else inputs.find(render.channelId, ids)
        val videos = files.filter { it.kind == AssetKind.VIDEO }.map { it.assetId }.toSet()
        val complete = ids.isNotEmpty() && files.size == ids.size
        return RenderFiles(files, rights.check(render.channelId, ids.filter { it in videos }), complete)
    }
}
