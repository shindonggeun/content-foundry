package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.LockedJob
import foundry.domainlayer.job.domain.model.NewJob
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.logging.withLogContext
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * 사람이 시킨 접수와 취소가 남기는 상태, 명령, 감사, 로그. [JobService] 와 [JobIntake] 가 같은 기록을 남기게 한다.
 * 부르는 쪽의 트랜잭션에서 쓴다.
 */
internal class JobChanges(
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val audit: AuditStore,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** [after] 가 남아 있으면 명령을 만들지 않는다. 모두 성공했을 때 orchestrator 가 만든다. */
    fun enqueue(actorId: UUID, new: NewJob, after: Set<UUID> = emptySet()): Job {
        val job = if (after.isEmpty()) jobs.insertReady(new) else jobs.insertAfter(new, after)
        if (job.status == JobStatus.READY) outbox.appendCommand(job)
        audit.record(AuditEvent(actorId, job.channelId, "JOB_REQUESTED", "JOB", job.id, job.traceId))
        logAfterCommit(job) { log.info("작업을 접수했습니다 type={} status={}", job.type, job.status) }
        return job
    }

    /** 잠근 작업 [locked] 를 [next] 로 멈춘다. [next] 는 [cancelled] 가 정한 상태다. */
    fun cancel(actorId: UUID, jobId: UUID, locked: LockedJob, next: JobStatus, traceId: String): Job {
        val stopped =
            jobs.stop(jobId, locked.status, next, "CANCEL_REQUESTED".takeIf { next == JobStatus.NEEDS_RECONCILIATION })
        record(actorId, "JOB_CANCELLED", stopped, traceId, "from" to locked.status, "to" to next, "generation" to locked.generation)
        return stopped
    }

    fun record(actorId: UUID, action: String, job: Job, traceId: String, vararg details: Pair<String, Any?>) {
        audit.record(
            AuditEvent(
                actorId, job.channelId, action, "JOB", job.id, traceId,
                details.filter { it.second != null }.associate { (name, value) -> name to "$value" },
            ),
        )
        logAfterCommit(job) {
            log.info("사람이 작업을 바꿨습니다 action={} status={} generation={}", action, job.status, job.dispatchGeneration)
        }
    }

    /** 롤백된 변경을 했다고 남기지 않는다. 이 요청이 아니라 작업을 접수한 요청의 traceId 를 붙인다. */
    private fun logAfterCommit(job: Job, write: () -> Unit) = TransactionSynchronizationManager.registerSynchronization(
        object : TransactionSynchronization {
            override fun afterCommit() = withLogContext(job.traceId, job.id, job.revision?.contentId, write)
        },
    )
}

/**
 * 취소한 작업의 상태. 취소할 수 없으면 null.
 *
 * 실행 중인 외부 요청은 이미 접수됐을 수 있다. 사람이 대조할 때까지 끝난 것으로 적지 않는다.
 */
internal fun cancelled(status: JobStatus, externalEffect: Boolean): JobStatus? = when (status) {
    JobStatus.RUNNING -> if (externalEffect) JobStatus.NEEDS_RECONCILIATION else JobStatus.CANCELLED
    JobStatus.WAITING_DEPENDENCY, JobStatus.READY, JobStatus.RETRY_WAIT, JobStatus.AWAITING_INPUT, JobStatus.BLOCKED ->
        JobStatus.CANCELLED
    JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.NEEDS_RECONCILIATION -> null
}
