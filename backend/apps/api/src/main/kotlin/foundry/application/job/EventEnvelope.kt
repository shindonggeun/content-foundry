package foundry.application.job

import java.time.Instant
import java.util.UUID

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
        /** 새로 접수한 [job] 의 실행 명령. generation 과 시각은 DB 에 적힌 값을 쓴다. 입력은 `jobs.input` 에서 읽는다. */
        fun requested(job: Job) = EventEnvelope(
            eventId = UUID.randomUUID(),
            eventType = job.type.requestedEvent,
            occurredAt = job.createdAt,
            traceId = job.traceId,
            channelId = job.channelId,
            aggregateType = "CHANNEL",
            aggregateId = job.channelId,
            subjectVersion = job.subjectVersion,
            jobId = job.id,
            dispatchGeneration = job.dispatchGeneration,
        )
    }
}
