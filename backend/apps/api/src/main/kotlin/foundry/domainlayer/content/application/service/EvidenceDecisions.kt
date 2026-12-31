package foundry.domainlayer.content.application.service

import foundry.domainlayer.content.application.port.out.EvidenceDecisionStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.EvidenceDecision
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 조사 회차에 내린 결정의 기록을 다른 도메인에 여는 곳. 권한, 해시, 판정은 부르는 쪽(discovery)이 안다(ADR-079). */
@Service
class EvidenceDecisions(private val store: EvidenceDecisionStore) {
    /** 부르는 쪽이 주제를 잠그고 먼저 확인할 것은 [EvidenceDecisionStore.append] 에 있다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun append(
        channelId: UUID,
        topicId: UUID,
        researchRevision: Int,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): EvidenceDecision = store.append(channelId, topicId, researchRevision, subjectHash, decision, notes, actorId, traceId)

    /** 주제에 마지막으로 내린 결정. 없으면 null. 지금도 유효하다는 뜻은 아니고 아무것도 잠그지 않는다. */
    fun findLatest(channelId: UUID, topicId: UUID): EvidenceDecision? = store.findLatest(channelId, topicId)
}
