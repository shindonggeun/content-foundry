package foundry.domainlayer.job.domain.model

import java.time.Duration
import java.util.UUID

/** 채널을 스스로 정지한 이유. 관리자가 고르는 사유는 `PauseReason` 이고 서로 섞지 않는다. */
enum class AutoPauseReason {
    /** 한 종류의 작업이 [AutoPauseRule.REPEATED_ERRORS] 번 이어서 같은 오류로 실패했다. */
    REPEATED_ERROR,

    /** 외부 요청의 결과를 모르는 작업이 [AutoPauseRule.UNRESOLVED_RESULTS] 개 쌓였다. */
    UNRESOLVED_RESULTS,
}

/**
 * 채널 하나를 정지할 근거.
 *
 * @param jobType [AutoPauseReason.REPEATED_ERROR] 일 때만 있다. 이 버전이 모르는 종류일 수 있어 이름으로 둔다
 * @param errorCode [AutoPauseReason.REPEATED_ERROR] 일 때만 있다
 */
data class AutoPauseCause(
    val channelId: UUID, val reason: AutoPauseReason, val jobs: Int, val jobType: String? = null, val errorCode: String? = null,
)

/** 자동 정지의 기준. 세는 범위는 `docs/production-pause-policy.md` 에 있다. */
object AutoPauseRule {
    const val REPEATED_ERRORS = 3
    const val UNRESOLVED_RESULTS = 3

    /** 접수한 지 이보다 오래된 작업은 보지 않는다. Kafka 가 명령을 보관하는 기간과 같다. */
    val WINDOW: Duration = Duration.ofDays(7)

    /**
     * 사람이 고치거나 취소한 결과. 이미 아는 일이라 멈춘 제작으로 알리지도 않는다(`StopNotices`). `PRODUCTION_PAUSED` 는 다르다.
     * 시도를 다 쓰고 끝난 것이라 제작을 재개해도 이어지지 않아, 사람이 다시 내야 한다.
     */
    val HUMAN_CAUSED_ERRORS = setOf("APPROVAL_STALE", "PRODUCTION_SUPERSEDED", "NARRATION_PLAN_OUTDATED", "CANCEL_REQUESTED")

    /**
     * 사람이 정지하거나 고치거나 취소했거나, 예산이나 공급사 한도가 막았거나, 작업을 시작한 사람의 구독을 쓸 수 없는 결과.
     * 장애가 아니므로 세지 않고, 이어진 오류를 끊지도 않는다. 예산과 한도는 돌아오면 저절로 풀리고 구독은 그 사람만의 일인데,
     * 채널을 정지하면 다른 사람의 작업과 비용이 들지 않는 작업까지 사람이 재개할 때까지 멈춘다.
     */
    val IGNORED_ERRORS = HUMAN_CAUSED_ERRORS + setOf(
        "PRODUCTION_PAUSED",
        "BUDGET_ACCOUNT_MISMATCH", "BUDGET_ACCOUNT_DISABLED", "BUDGET_PRICE_UNKNOWN", "BUDGET_CASH_NOT_ALLOWED", "BUDGET_NO_POOL",
        "BUDGET_POOL_BLOCKED", "BUDGET_OBSERVATION_MISSING", "BUDGET_OBSERVATION_STALE", "BUDGET_EXHAUSTED",
        "RESEARCH_ANSWER_STOPPED", "RESEARCH_CONVERSATION_ARCHIVED", "RESEARCH_CONVERSATION_BUSY",
        "RESEARCH_REQUESTER_NOT_ALLOWED", "TEXT_LIMIT_REACHED",
        "TEXT_NOT_CONNECTED", "TEXT_RELOGIN_REQUIRED", "TEXT_NOT_OWNER", "TEXT_OWNER_INACTIVE", "TEXT_CONSENT_REQUIRED",
    )
}
