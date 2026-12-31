package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.FirstReviewDecision
import foundry.domainlayer.content.domain.model.FirstReviewSubject
import java.util.UUID

interface FirstReviewDecisionStore {
    /**
     * 대상의 다음 결정을 넣는다.
     *
     * 부르는 쪽이 대상을 잠근 `READ COMMITTED` 트랜잭션에서, [subjectHash] 가 지금 계산한 해시인지, 승인해도 되는지 먼저 확인한다.
     * 주제는 `topics`, 제작은 `contents` 의 행을 잠근다. DB 는 해시를 모른다. 없는 대상, 다른 채널, 겹친 순번은 거절하지만
     * 이유를 알릴 수 없는 제약 위반으로 끝난다.
     *
     * @param subjectVersion 주제는 1, 제작은 revision 의 번호
     */
    fun append(
        channelId: UUID,
        subject: FirstReviewSubject,
        subjectId: UUID,
        subjectVersion: Int,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): FirstReviewDecision

    /** 대상에 마지막으로 내린 결정. 없거나 이 채널의 대상이 아니면 null. 지금도 유효하다는 뜻은 아니고 아무것도 잠그지 않는다. */
    fun findLatest(channelId: UUID, subject: FirstReviewSubject, subjectId: UUID): FirstReviewDecision?
}
