package foundry.domainlayer.production.application.port.out

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionProblem
import foundry.domainlayer.production.domain.model.ProductionScene
import java.util.UUID

/** 접수가 render 에 묻는 것. render 가 production 을 참조하므로 거꾸로 부르지 않고 render 가 구현한다. */
interface ProductionRendering {
    /** 이 장면으로 완성본을 합성할 수 없는 이유. 합성할 때와 같은 계산이다. 모든 장면에 영상이 연결된 제작만 묻는다. */
    fun findProblems(
        channelId: UUID, scenes: List<ProductionScene>, captionPresetId: String, narrationTrackId: UUID?,
    ): List<ProductionProblem>

    /** 이 제작의 완성본을 이미 적었는지. 잠그지 않는다. */
    fun isFinished(production: Production): Boolean
}
