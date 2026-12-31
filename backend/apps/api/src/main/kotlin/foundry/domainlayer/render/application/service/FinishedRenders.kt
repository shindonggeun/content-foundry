package foundry.domainlayer.render.application.service

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.render.application.port.out.FinishedRenderReader
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.domain.model.FinishedRender
import foundry.domainlayer.render.domain.model.RenderBlock
import foundry.domainlayer.render.domain.model.renderBlocks
import org.springframework.stereotype.Service

/** 사람이 확인할 완성본. 제작이 지금도 유효한지는 보지 않는다. */
@Service
class FinishedRenders(private val renders: FinishedRenderReader, private val inputs: RenderInputReader) {
    /** 아직 완성하지 않았으면 null. */
    fun find(production: Production): FinishedRender? = renders.find(production)

    /**
     * 완성본에 든 파일 때문에 승인할 수 없는 이유. 비어 있어야 통과다. 권리는 바뀔 수 있으므로 결과를 저장해 두지 않고 쓸 때마다
     * 부른다. [scenes] 는 이 제작의 장면이다. 앱이 만든 음성은 줄마다 상업 이용도 봐야 하므로 부르는 쪽이 따로 본다.
     *
     * 비어 있어도 제작이 유효하다는 뜻은 아니다. 승인에 쓸 때는 같은 트랜잭션에서 `Productions.findStop` 을 먼저 본다.
     */
    fun findBlocks(render: FinishedRender, scenes: List<ProductionScene>): List<RenderBlock> {
        val files = render.inputIds?.let { inputs.find(render.channelId, it) }.orEmpty()
        return renderBlocks(render, scenes, files)
    }
}
