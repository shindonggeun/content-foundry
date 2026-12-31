package foundry.domainlayer.production.application.port.out

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionApprovals
import java.util.UUID

interface ProductionStore {
    /**
     * 콘텐츠의 다음 제작을 넣는다.
     *
     * 부르는 쪽이 콘텐츠와 주제를 잠근 `READ COMMITTED` 트랜잭션에서, 네 승인이 각각 대상의 유효한 마지막 결정인지 먼저 확인한다.
     * DB 는 종류, 결정, 주제, 현재 revision, 보관만 본다. 이미 이 승인 네 건으로 만든 제작이 있으면 제약 위반이다.
     */
    fun append(channelId: UUID, contentId: UUID, revisionId: UUID, approvals: ProductionApprovals): Production

    /** 이 채널의 제작이 아니면 null. */
    fun find(channelId: UUID, productionId: UUID): Production?

    /**
     * 콘텐츠의 지금 제작. 아직 없으면 null.
     *
     * 마지막 결정 네 건으로 만든 제작이 있으면 언제나 이것이다. 그래서 같은 확인을 다시 접수했는지는 이것의 승인만 견주면 안다.
     */
    fun findCurrent(channelId: UUID, contentId: UUID): Production?
}
