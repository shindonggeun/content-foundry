package foundry.domainlayer.render.application.service

import foundry.domainlayer.production.application.port.out.ProductionRendering
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionProblem
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.render.application.port.out.RenderStore
import foundry.domainlayer.render.domain.model.TimelineRejectedException
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class RenderedProductions(private val timelines: ProductionTimelines, private val renders: RenderStore) : ProductionRendering {
    override fun findProblems(
        channelId: UUID, scenes: List<ProductionScene>, captionPresetId: String, narrationTrackId: UUID?, maxGeneratedMs: Int?,
        reused: Map<UUID, UUID>,
    ): List<ProductionProblem> = try {
        timelines.build(channelId, scenes, captionPresetId, narrationTrackId, generated = reused, maxGeneratedMs)
        emptyList()
    } catch (rejected: TimelineRejectedException) {
        rejected.problems.map { ProductionProblem(it.sceneNo, it.reason) }
    }

    override fun isFinished(production: Production): Boolean = renders.exists(production)
}
