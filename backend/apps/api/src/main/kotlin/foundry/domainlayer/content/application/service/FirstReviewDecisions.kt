package foundry.domainlayer.content.application.service

import foundry.domainlayer.content.application.port.out.FirstReviewDecisionStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.FirstReviewDecision
import foundry.domainlayer.content.domain.model.FirstReviewSubject
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 주제와 제작에 내린 결정의 기록을 다른 도메인에 여는 곳. 권한, 해시, 판정은 부르는 쪽(production)이 안다(ADR-085). */
@Service
class FirstReviewDecisions(private val store: FirstReviewDecisionStore) {
    /** 부르는 쪽이 대상을 잠그고 먼저 확인할 것은 [FirstReviewDecisionStore.append] 에 있다. */
    @Transactional(propagation = Propagation.MANDATORY)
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
    ): FirstReviewDecision =
        store.append(channelId, subject, subjectId, subjectVersion, subjectHash, decision, notes, actorId, traceId)

    /** 대상에 마지막으로 내린 결정. 없으면 null. 지금도 유효하다는 뜻은 아니고 아무것도 잠그지 않는다. */
    fun findLatest(channelId: UUID, subject: FirstReviewSubject, subjectId: UUID): FirstReviewDecision? =
        store.findLatest(channelId, subject, subjectId)
}
