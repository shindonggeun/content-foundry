package foundry.application.job

import java.time.Instant
import java.util.UUID

/** `contracts/openapi.yaml` 의 `JobStatus` 와 같다. 전이 규칙은 `docs/workflow-design.md` 에 있다. */
enum class JobStatus {
    WAITING_DEPENDENCY, READY, RUNNING, SUCCEEDED, RETRY_WAIT,
    AWAITING_INPUT, BLOCKED, FAILED, CANCELLED, NEEDS_RECONCILIATION,
}

/**
 * [topicSuffix] 는 `contracts/kafka/topics.txt` 의 이름이고, [consumerRole] 은 consumer group 의 이름이자
 * `inbox_events.consumer_role` 이다. 환경 이름은 Kafka adapter 가 붙인다.
 */
enum class JobType(val topicSuffix: String, val requestedEvent: String, val consumerRole: String) {
    DISCOVERY_RUN("job.discovery.v1", "DISCOVERY_RUN_REQUESTED", "discovery-v1"),
}

data class Job(
    val id: UUID,
    val channelId: UUID,
    val subjectVersion: Int,
    val type: JobType,
    val status: JobStatus,
    val dispatchGeneration: Int,
    val nextRunAt: Instant,
    val lastErrorCode: String?,
    val traceId: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val attempts: List<JobAttempt> = emptyList(),
)

/** 실행 중이면 [endedAt] 과 [outcome] 이 null 이다. */
class JobAttempt(val attemptNo: Int, val startedAt: Instant, val endedAt: Instant?, val outcome: String?)
