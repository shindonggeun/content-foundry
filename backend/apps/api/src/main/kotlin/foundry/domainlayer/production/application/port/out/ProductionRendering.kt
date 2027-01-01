package foundry.domainlayer.production.application.port.out

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionProblem
import foundry.domainlayer.production.domain.model.ProductionScene
import java.util.UUID

/** 접수가 render 에 묻는 것. render 가 production 을 참조하므로 거꾸로 부르지 않고 render 가 구현한다. */
interface ProductionRendering {
    /**
     * 이 장면으로 완성본을 합성할 수 없는 이유. 합성할 때와 같은 계산이다.
     * @param maxGeneratedMs 영상을 연결하지 않은 장면을 접수한 뒤에 만들면 그 영상의 최대 길이. 그 장면은 영상이 있는 것으로 보고 길이만
     *   따진다. null 이면 영상이 없는 것이 문제다
     * @param reused 앞 제작에서 가져다 쓸 영상의 파일 ID 를 장면 ID 로 찾는 것. 만들 장면으로 보지 않고 지금 그 파일로 따진다
     */
    fun findProblems(
        channelId: UUID, scenes: List<ProductionScene>, captionPresetId: String, narrationTrackId: UUID?, maxGeneratedMs: Int?,
        reused: Map<UUID, UUID> = emptyMap(),
    ): List<ProductionProblem>

    /** 이 제작의 완성본을 이미 적었는지. 잠그지 않는다. */
    fun isFinished(production: Production): Boolean
}
