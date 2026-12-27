package foundry.application.job

import org.springframework.transaction.annotation.Transactional
import java.time.Duration

/** 실행 중인 작업의 lease 연장과 완료. 둘 다 lease 를 아직 가진 실행만 할 수 있다. */
@Transactional
class JobCompletion(
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val leaseTtl: Duration,
) {
    /** false 면 lease 를 잃었다. 예외면 늘어났는지 알 수 없다. */
    fun heartbeat(job: AcceptedJob): Boolean = jobs.extendLease(job, leaseTtl)

    /** 상태, 시도, 결과 이벤트를 함께 커밋한다. false 면 lease 를 잃어 아무것도 쓰지 않았다. */
    fun succeed(job: AcceptedJob): Boolean {
        val done = jobs.succeed(job) ?: return false
        val event = EventEnvelope.succeeded(done, causationId = job.commandEventId)
        outbox.append(WorkflowEvents.TOPIC_SUFFIX, partitionKey = event.aggregateId.toString(), event)
        return true
    }
}
