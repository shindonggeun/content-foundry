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

/** 레코드를 DLT 로 옮기는 이유. 이름이 그대로 `dlt-reason` 헤더의 값이다. 업무 실패는 옮기지 않는다. */
enum class DeadLetterReason {
    UNSUPPORTED_VERSION, ENVELOPE_INVALID;

    companion object {
        /** @param field 결함이 있는 봉투의 필드 */
        fun of(field: String) = if (field == "schemaVersion") UNSUPPORTED_VERSION else ENVELOPE_INVALID
    }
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

        /**
         * 끝난 [job] 의 결과. 종류를 가리지 않고 이름이 같아 orchestrator 가 작업 종류를 몰라도 된다.
         * [causationId] 는 그 실행을 시작한 명령이다. lease 회수가 끝냈으면 없다.
         */
        fun result(job: Job, causationId: UUID?): EventEnvelope {
            val eventType = when (job.status) {
                JobStatus.SUCCEEDED -> WorkflowEvents.JOB_SUCCEEDED
                JobStatus.FAILED -> WorkflowEvents.JOB_FAILED
                else -> error("끝나지 않은 작업입니다: ${job.status}")
            }
            return of(job, eventType, job.updatedAt, causationId)
        }

        private fun of(job: Job, eventType: String, occurredAt: Instant, causationId: UUID?) = EventEnvelope(
            eventId = UUID.randomUUID(),
            eventType = eventType,
            occurredAt = occurredAt,
            traceId = job.traceId,
            channelId = job.channelId,
            aggregateType = if (job.revision == null) "CHANNEL" else "CONTENT",
            aggregateId = job.revision?.contentId ?: job.channelId,
            subjectVersion = job.subjectVersion,
            jobId = job.id,
            dispatchGeneration = job.dispatchGeneration,
            contentId = job.revision?.contentId,
            revisionId = job.revision?.id,
            causationId = causationId,
        )
    }
}

/** READY 가 된 [job] 의 실행 명령을 넣는다. */
internal fun OutboxStore.appendCommand(job: Job, causationId: UUID? = null) = append(
    job.type.topicSuffix, partitionKey = job.id.toString(), EventEnvelope.requested(job, job.updatedAt, causationId),
)

/** 끝난 [job] 의 결과를 orchestrator 에 알린다. */
internal fun OutboxStore.appendResult(job: Job, causationId: UUID? = null) {
    val envelope = EventEnvelope.result(job, causationId)
    append(WorkflowEvents.TOPIC_SUFFIX, partitionKey = envelope.aggregateId.toString(), envelope)
}
