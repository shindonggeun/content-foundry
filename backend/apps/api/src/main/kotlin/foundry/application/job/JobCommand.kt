package foundry.application.job

import java.time.Instant
import java.util.UUID

/** relay 가 잡은 outbox 행. [envelope] 은 저장된 JSON 이고, relay 가 모르는 필드도 그대로 보낸다. */
class ClaimedEvent(
    val eventId: UUID,
    val topicSuffix: String,
    val partitionKey: String,
    val envelope: String,
    val createdAt: Instant,
)

/** 봉투에서 수락 판정에 쓰는 값. 형식은 Kafka adapter 가 확인했다. */
data class JobCommand(
    val eventId: UUID,
    val traceId: String,
    val channelId: UUID,
    val subjectVersion: Int,
    val jobId: UUID,
    val generation: Int,
    val type: JobType,
)

/** 잠근 작업 행. [due] 는 DB 시각으로 판정한 값이다. */
data class JobForAcceptance(
    val channelId: UUID,
    val type: JobType,
    val subjectVersion: Int,
    val status: JobStatus,
    val generation: Int,
    val attempt: Int,
    val maxAttempts: Int,
    val due: Boolean,
)

/** 수락을 커밋한 작업. 결과는 [leaseToken] 과 [generation] 이 그대로일 때만 쓸 수 있다. */
class AcceptedJob(
    val id: UUID,
    val channelId: UUID,
    val type: JobType,
    val generation: Int,
    val attempt: Int,
    val leaseToken: UUID,
    val traceId: String,
    val input: Map<String, String>,
)

sealed interface AcceptResult {
    class Accepted(val job: AcceptedJob) : AcceptResult

    /** 다시 와도 결과가 같은 명령. 이유를 inbox 에 남기고 작업은 바꾸지 않는다. */
    data class Ignored(val reason: IgnoreReason) : AcceptResult

    /** 이미 처리한 이벤트. 아무것도 쓰지 않는다. */
    data object Duplicate : AcceptResult
}

/** `inbox_events.reason`. 뜻은 `docs/workflow-design.md` 에 있다. */
enum class IgnoreReason {
    JOB_NOT_FOUND, ENVELOPE_MISMATCH, STALE_GENERATION, GENERATION_AHEAD, JOB_NOT_READY, ATTEMPTS_EXHAUSTED,
}
