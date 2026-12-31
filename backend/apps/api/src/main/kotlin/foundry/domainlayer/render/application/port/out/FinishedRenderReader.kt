package foundry.domainlayer.render.application.port.out

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.render.domain.model.FinishedRender
import java.util.UUID

interface FinishedRenderReader {
    /** 아직 완성하지 않았으면 null. */
    fun find(production: Production): FinishedRender?

    /** 완성본이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(renderId: UUID, userId: UUID): FinishedRender?
}
