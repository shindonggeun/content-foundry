package foundry.domainlayer.content.domain.model

import java.time.Instant
import java.util.UUID

/** 1차 확인이 대본, 근거의 승인과 함께 묶는 두 승인의 대상(ADR-083). 이름이 `approvals.kind` 다. */
enum class FirstReviewSubject {
    TOPIC,

    /** 이 대본으로 만들 제작. revision 을 가리키고, 무엇을 확인했는지는 해시가 묶는다. */
    PRODUCTION,
}

/**
 * 주제나 제작에 내린 결정 하나. 저장한 결정은 바뀌지 않고 새 결정만 쌓인다.
 * content 는 기록만 맡는다. 해시의 규칙과 지금도 유효한지는 production 이 안다(ADR-085).
 */
class FirstReviewDecision(
    val id: UUID,
    /** 주제나 revision 의 ID. */
    val subjectId: UUID,
    /** 주제는 언제나 1, 제작은 revision 의 번호다. */
    val subjectVersion: Int,
    /** 결정할 때의 해시. */
    val subjectHash: String,
    val decision: ApprovalDecision,
    val notes: String?,
    val decidedBy: UUID,
    val decidedAt: Instant,
)
