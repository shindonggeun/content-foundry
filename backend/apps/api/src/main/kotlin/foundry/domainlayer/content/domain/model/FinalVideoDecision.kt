package foundry.domainlayer.content.domain.model

import java.time.Instant
import java.util.UUID

/**
 * 완성본에 내린 결정 하나. 저장한 결정은 바뀌지 않고 새 결정만 쌓인다.
 * content 는 기록과 콘텐츠의 상태만 맡는다. 해시의 규칙과 지금도 유효한지는 publishing 이 안다(ADR-095).
 */
class FinalVideoDecision(
    val id: UUID,
    val renderId: UUID,
    /** 완성본에는 버전이 없어 그 제작의 번호를 적는다. */
    val productionNo: Int,
    /** 결정할 때의 해시. */
    val subjectHash: String,
    val decision: ApprovalDecision,
    val notes: String?,
    val decidedAt: Instant,
)
