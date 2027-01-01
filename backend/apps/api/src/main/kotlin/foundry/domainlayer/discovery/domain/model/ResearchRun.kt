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
    /** [ResearchStarter] 의 이름. */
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
 * 원문, 인용, 주소는 따로 담지 않는다. [statement] 도 확인되지 않은 외부 글이라 주소나 지시문이 들어 있을 수 있다.
 */
class HeldClaim(val claim: Int, val evidence: Int?, val reason: String, val statement: String)

/** 조사를 시작한 쪽. 사람이 접수했거나, 예약한 수집이 소재를 고르고 시작했다. */
enum class ResearchStarter { USER, SCHEDULE }

/** 실행이 하는 일. 앞에서부터 한 단계씩 간다. 마친 실행에 적는 `DONE` 은 할 일이 아니라 여기에 없다. */
enum class ResearchStage { COLLECT, VERIFY, REWRITE, DRAFT }

/** 실행을 `HELD` 로 끝내는 이유. 뜻은 `docs/workflow-design.md` 에 있다. */
enum class ResearchHold {
    TOPIC_CLOSED, RESEARCH_CHANGED, EVIDENCE_APPROVED, RESEARCH_INVALID, UNSUPPORTED_CLAIMS, NO_USABLE_CLAIMS, DRAFT_INVALID,
}

/** 한 실행이 다시 쓰는 횟수의 한도. V42 의 CHECK 와 같다. */
private const val MAX_REWRITES = 2

/** 이어서 실행할 때 보는 실행. [stage] 는 이 버전이 모르는 단계면 null 이다. */
class ResearchProgress(
    val id: UUID,
    val topicId: UUID,
    /** false 면 예약이 시작했다. */
    val startedByUser: Boolean,
    val requestedBy: UUID,
    val baseResearchRevision: Int,
    val stage: ResearchStage?,
    /** 지금 하는 다시 쓰기도 센다. */
    val rewriteCount: Int,
    val conversationId: UUID?,
    /** 보내고 결과를 기다리는 답변. */
    val openMessageId: UUID?,
    /** 지금 확인할 주장이 든 답변. */
    val claimsMessageId: UUID?,
    /** 이 실행이 저장한 회차. */
    val researchRevision: Int?,
    val ended: Boolean,
) {
    val canRewrite: Boolean get() = rewriteCount < MAX_REWRITES

    /** [claimsMessageId] 가 다시 쓴 답변이다. 횟수는 `REWRITE` 로 옮길 때 오르므로 그 단계에서는 아직 앞의 답변을 가리킨다. */
    val claimsRewritten: Boolean get() = rewriteCount > (if (stage == ResearchStage.REWRITE) 1 else 0)
}

/** 최근에 만든 것부터 보여 주는 목록의 자리. 같은 시각은 ID 로 가른다. */
class ResearchRunPosition(val createdAt: Instant, val id: UUID)
