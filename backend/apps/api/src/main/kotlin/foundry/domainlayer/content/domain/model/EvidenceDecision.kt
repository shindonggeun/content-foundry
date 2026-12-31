package foundry.domainlayer.content.domain.model

import java.time.Instant
import java.util.UUID

/**
 * 주제의 조사 회차에 내린 결정 하나. 저장한 결정은 바뀌지 않고 새 결정만 쌓인다(ADR-079).
 * content 는 기록만 맡는다. 해시의 규칙과 지금도 유효한지는 discovery 가 안다.
 */
class EvidenceDecision(
    val id: UUID,
    val topicId: UUID,
    val researchRevision: Int,
    /** 결정할 때의 `approval-evidence-v1`. */
    val subjectHash: String,
    val decision: ApprovalDecision,
    val notes: String?,
    val decidedAt: Instant,
)
