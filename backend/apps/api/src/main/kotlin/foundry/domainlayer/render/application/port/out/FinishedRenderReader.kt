package foundry.domainlayer.render.application.port.out

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.render.domain.model.FinishedRender

fun interface FinishedRenderReader {
    /** 아직 완성하지 않았으면 null. */
    fun find(production: Production): FinishedRender?
}
