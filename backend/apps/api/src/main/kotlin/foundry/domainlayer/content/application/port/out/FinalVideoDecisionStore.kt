package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.FinalVideoDecision
import java.util.UUID

interface FinalVideoDecisionStore {
    /**
     * 완성본의 다음 결정을 넣는다. 부르는 쪽이 `contents` 행을 잠근 `READ COMMITTED` 트랜잭션에서 부른다.
     * DB 는 해시를 모른다. 다른 채널의 완성본, 그 제작이 아닌 번호, 겹친 순번은 거절하지만 이유를 알릴 수 없는 제약 위반으로 끝난다.
     */
    fun append(
        channelId: UUID,
        renderId: UUID,
        productionNo: Int,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): FinalVideoDecision

    /** 완성본에 마지막으로 내린 결정. 없거나 이 채널의 완성본이 아니면 null. 지금도 유효하다는 뜻은 아니고 아무것도 잠그지 않는다. */
    fun findLatest(channelId: UUID, renderId: UUID): FinalVideoDecision?

    /** 지금 트랜잭션이 문장마다 그때까지 커밋된 것을 읽는지. 스냅샷을 고정한 트랜잭션이면 false 다. */
    fun readsCommitted(): Boolean
}
