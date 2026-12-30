package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.WorkflowEvents
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 결과 이벤트에서 결합에 쓰는 값. 형식은 Kafka adapter 가 확인했다. */
data class WorkflowEvent(
    val eventId: UUID,
    val eventType: String,
    val traceId: String,
    val channelId: UUID,
    val jobId: UUID?,
    val contentId: UUID? = null,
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
        // 실패도 같은 길로 처리한다. 밀린 사이 다시 실행해 성공했으면 이 이벤트가 연다
        val known = event.eventType in WorkflowEvents.JOB_RESULTS
        val ignoredReason = if (known) null else "UNKNOWN_EVENT_TYPE"
        if (!inbox.record(WorkflowEvents.CONSUMER_ROLE, event.eventId, ignoredReason)) return JoinResult.Duplicate
        if (!known) return JoinResult.Ignored
        val released = jobs.releaseDependents(checkNotNull(event.jobId), event.channelId)
        released.forEach { outbox.appendCommand(it, causationId = event.eventId) }
        return JoinResult.Released(released.map { it.id })
    }
}
