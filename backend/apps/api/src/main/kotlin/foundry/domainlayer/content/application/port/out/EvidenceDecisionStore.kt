package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.EvidenceDecision
import java.util.UUID

interface EvidenceDecisionStore {
    /**
     * 주제의 다음 결정을 넣는다.
     *
     * 부르는 쪽이 주제를 `FOR UPDATE` 로 잠근 `READ COMMITTED` 트랜잭션에서, [researchRevision] 이 봉인한 최근 회차이고 [subjectHash] 가 지금
     * 계산한 해시인지, 승인해도 되는지 먼저 확인한다. DB 는 해시와 판정을 모른다. 없거나 지난 회차와 겹친 순번은 거절하지만
     * 이유를 알릴 수 없는 제약 위반으로 끝난다.
     */
    fun append(
        channelId: UUID,
        topicId: UUID,
        researchRevision: Int,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): EvidenceDecision

    /** 주제에 마지막으로 내린 결정. 없거나 이 채널의 주제가 아니면 null. 지금도 유효하다는 뜻은 아니고 아무것도 잠그지 않는다. */
    fun findLatest(channelId: UUID, topicId: UUID): EvidenceDecision?
}
