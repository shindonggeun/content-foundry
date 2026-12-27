package foundry.application.job

import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 결과 이벤트에서 결합에 쓰는 값. 형식은 Kafka adapter 가 확인했다. */
data class WorkflowEvent(
    val eventId: UUID,
    val eventType: String,
    val traceId: String,
    val channelId: UUID,
    val jobId: UUID?,
)

sealed interface JoinResult {
    /** 이 이벤트로 실행할 수 있게 된 작업. 아직 기다릴 것이 남았으면 비어 있다. */
    data class Released(val jobIds: List<UUID>) : JoinResult

    /** 모르는 종류. inbox 에 남기고 넘긴다. */
    data object Ignored : JoinResult

    /** 이미 처리한 이벤트. 아무것도 쓰지 않는다. */
    data object Duplicate : JoinResult
}

/**
 * 끝난 작업을 기다리던 작업을 연다. inbox, 상태, 실행 명령을 함께 커밋한다.
 *
 * 이벤트는 다시 확인하라는 신호로만 쓰고 판정은 DB 상태로 한다. 그래서 이벤트의 순서와 관계없이 결과가 같다.
 */
@Transactional
class JobJoin(private val jobs: JobStore, private val inbox: InboxStore, private val outbox: OutboxStore) {
    fun handle(event: WorkflowEvent): JoinResult {
        val known = event.eventType == WorkflowEvents.JOB_SUCCEEDED
        val ignoredReason = if (known) null else "UNKNOWN_EVENT_TYPE"
        if (!inbox.record(WorkflowEvents.CONSUMER_ROLE, event.eventId, ignoredReason)) return JoinResult.Duplicate
        if (!known) return JoinResult.Ignored
        val released = jobs.releaseDependents(checkNotNull(event.jobId), event.channelId)
        released.forEach { job ->
            val command = EventEnvelope.requested(job, occurredAt = job.updatedAt, causationId = event.eventId)
            outbox.append(job.type.topicSuffix, partitionKey = job.id.toString(), command)
        }
        return JoinResult.Released(released.map { it.id })
    }
}
