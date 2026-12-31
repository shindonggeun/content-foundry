package foundry.domainlayer.job.domain.model

import java.time.Instant
import java.util.UUID

/** 봉투에서 수락 판정에 쓰는 값. 형식은 Kafka adapter 가 확인했다. */
data class JobCommand(
    val eventId: UUID,
    val traceId: String,
    val channelId: UUID,
    val subjectVersion: Int,
    val jobId: UUID,
    val generation: Int,
    val type: JobType,
    /** 대기 시간을 잴 때만 쓰고 판정에는 쓰지 않는다. 없거나 틀리면 null 이다. */
    val occurredAt: Instant? = null,
    val contentId: UUID? = null,
)

/** 잠근 작업 행. [due] 는 DB 시각으로 판정한 값이다. revision 이 대상이 아니면 [revisionId] 와 [scriptApprovalId] 가 null 이다. */
data class LockedJob(
    val channelId: UUID,
    val type: JobType,
    val subjectVersion: Int,
    val status: JobStatus,
    val generation: Int,
    val attempt: Int,
    val maxAttempts: Int,
    val due: Boolean,
    val lastErrorCode: String?,
    val revisionId: UUID? = null,
    val scriptApprovalId: UUID? = null,
)

/** 수락을 커밋한 작업. 결과는 [leaseToken] 과 [generation] 이 그대로일 때만 쓸 수 있다. */
class AcceptedJob(
    val id: UUID,
    val channelId: UUID,
    val type: JobType,
    val generation: Int,
    val attempt: Int,
    val maxAttempts: Int,
    val leaseToken: UUID,
    val traceId: String,
    val input: Map<String, String>,
    /** 결과 이벤트의 `causationId` 가 된다. DB 에는 저장하지 않는다. */
    val commandEventId: UUID,
    val contentId: UUID? = null,
)

sealed interface AcceptResult {
    class Accepted(val job: AcceptedJob) : AcceptResult

    /** 다시 와도 결과가 같은 명령. 이유를 inbox 에 남기고, [IgnoreReason.APPROVAL_STALE] 이 아니면 작업은 바꾸지 않는다. */
    data class Ignored(val reason: IgnoreReason) : AcceptResult

    /** 정지한 채널의 명령. 작업은 시도를 쓰지 않고 `RETRY_WAIT` 가 되며, 재개한 뒤 새 명령으로 실행한다. */
    data object Held : AcceptResult

    /** 이미 처리한 이벤트. 아무것도 쓰지 않는다. */
    data object Duplicate : AcceptResult
}

/** `inbox_events.reason`. 뜻은 `docs/workflow-design.md` 에 있다. */
enum class IgnoreReason {
    JOB_NOT_FOUND, ENVELOPE_MISMATCH, STALE_GENERATION, GENERATION_AHEAD, JOB_NOT_READY, APPROVAL_STALE,
    ATTEMPTS_EXHAUSTED,
}
