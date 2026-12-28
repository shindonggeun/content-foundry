package foundry.application.job

import java.time.Instant
import java.util.UUID

/** worker 가 결과를 알리는 토픽. [JobType] 의 값처럼 환경 이름은 Kafka adapter 가 붙인다. */
object WorkflowEvents {
    const val TOPIC_SUFFIX = "workflow.events.v1"
    const val CONSUMER_ROLE = "orchestrator-v1"
    const val JOB_SUCCEEDED = "JOB_SUCCEEDED"
    const val JOB_FAILED = "JOB_FAILED"

    /** 끝난 작업을 알리는 종류. 봉투에 `jobId` 가 반드시 있다. */
    val JOB_RESULTS = setOf(JOB_SUCCEEDED, JOB_FAILED)
}

/**
 * Kafka 로 보낼 봉투. 필드 이름이 그대로 JSON 키가 되고, 값이 없는 키도 null 로 보낸다.
 * 형식은 `contracts/kafka/event-envelope-v1.schema.json` 에 있다.
 */
class EventEnvelope(
    val eventId: UUID,
    val eventType: String,
    val occurredAt: Instant,
    val traceId: String,
    val channelId: UUID,
    val aggregateType: String,
    val aggregateId: UUID,
    val subjectVersion: Int,
    val jobId: UUID?,
    val dispatchGeneration: Int?,
    val topicId: UUID? = null,
    val contentId: UUID? = null,
    val revisionId: UUID? = null,
    val causationId: UUID? = null,
    val payload: Map<String, Any?> = emptyMap(),
) {
    val schemaVersion = 1

    companion object {
        /** [job] 의 실행 명령. generation 은 DB 에 적힌 값을 쓰고, worker 는 입력을 `jobs.input` 에서 읽는다. */
        fun requested(job: Job, occurredAt: Instant, causationId: UUID? = null) =
            of(job, job.type.requestedEvent, occurredAt, causationId)

        /** 끝난 [job] 의 결과. 종류를 가리지 않고 이름이 같아 orchestrator 가 작업 종류를 몰라도 된다. */
        fun succeeded(job: Job, causationId: UUID) =
            of(job, WorkflowEvents.JOB_SUCCEEDED, job.updatedAt, causationId)

        /** 더 시도하지 않는 [job]. lease 회수가 끝냈으면 원인이 된 이벤트가 없다. */
        fun failed(job: Job, causationId: UUID?) =
            of(job, WorkflowEvents.JOB_FAILED, job.updatedAt, causationId)

        private fun of(job: Job, eventType: String, occurredAt: Instant, causationId: UUID?) = EventEnvelope(
            eventId = UUID.randomUUID(),
            eventType = eventType,
            occurredAt = occurredAt,
            traceId = job.traceId,
            channelId = job.channelId,
            aggregateType = "CHANNEL",
            aggregateId = job.channelId,
            subjectVersion = job.subjectVersion,
            jobId = job.id,
            dispatchGeneration = job.dispatchGeneration,
            causationId = causationId,
        )
    }
}
