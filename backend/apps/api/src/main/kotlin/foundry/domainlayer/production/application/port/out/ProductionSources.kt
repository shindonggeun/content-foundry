package foundry.domainlayer.production.application.port.out

import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.ReviewedTopic
import java.util.UUID

/** 콘텐츠의 지금 주제와 대본. */
class ReviewedContent(
    val topic: ReviewedTopic,
    /** 현재 revision. 아직 없으면 null. */
    val revisionId: UUID?,
    /** 현재 revision 의 주장 연결이 고정한 조사 회차. 연결한 적이 없으면 null. */
    val linkedResearch: Int?,
)

/** 제작의 재료. 다른 도메인이 쓴 것을 사용자 없이 읽는다. worker 도 쓴다. */
interface ProductionSources {
    /** 트랜잭션이 끝날 때까지 콘텐츠를 잠그고 그 주제의 ID 를 돌려준다. 이 채널의 콘텐츠가 아니면 null. */
    fun lockContent(channelId: UUID, contentId: UUID): UUID?

    /** 잠그지 않는다. 이 채널의 콘텐츠가 아니면 null. */
    fun findContent(channelId: UUID, contentId: UUID): ReviewedContent?

    /** revision 의 장면과 지금 연결한 영상을 장면 순서로. 이 채널의 revision 이 아니면 비어 있다. */
    fun findScenes(channelId: UUID, revisionId: UUID): List<ProductionScene>
}
