package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.job.domain.model.JobStatus
import java.time.Instant
import java.util.UUID

/**
 * 조사 작업 하나가 어디까지 했는지와 결과. [id] 는 작업의 ID 와 같고 [status] 는 그 작업의 지금 상태다. 끝나지 않았으면
 * [outcome] 과 [endedAt] 이 null 이고, [holdReason] 은 보류한 실행에만 있다.
 *
 * [stage], [outcome], [holdReason] 은 이 버전이 모르는 값도 읽을 수 있게 적힌 그대로 둔다. 값의 목록은
 * `contracts/openapi.yaml` 에 있다.
 */
class ResearchRun(
    val id: UUID,
    val status: JobStatus,
    /** `USER` 는 사람이, `SCHEDULE` 은 예약이 시작했다. */
    val startedBy: String,
    /** 접수할 때 가장 최근 조사 회차. 조사한 적이 없으면 0 이다. */
    val baseResearchRevision: Int,
    val stage: String,
    val rewriteCount: Int,
    val conversationId: UUID?,
    /** 이 실행이 저장한 회차. */
    val researchRevision: Int?,
    val draftMessageId: UUID?,
    val outcome: String?,
    val holdReason: String?,
    val heldClaims: List<HeldClaim>,
    val createdAt: Instant,
    val updatedAt: Instant,
    val endedAt: Instant?,
)

/**
 * 보류한 실행에 남은 주장. [claim] 과 [evidence] 는 답변 속의 순서이고 0 부터다. [evidence] 가 null 이면 주장 전체의 문제다.
 * 원문, 인용, 주소는 담지 않는다. 답변에 그대로 있다.
 */
class HeldClaim(val claim: Int, val evidence: Int?, val reason: String, val statement: String)

/** 최근에 만든 것부터 보여 주는 목록의 자리. 같은 시각은 ID 로 가른다. */
class ResearchRunPosition(val createdAt: Instant, val id: UUID)
