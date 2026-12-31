package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.AttemptEnd
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.job.domain.model.attemptEnd
import org.springframework.transaction.annotation.Transactional
import java.time.Duration

/**
 * 실행 중인 작업의 lease 연장과 완료, 실패 기록. 모두 lease 를 아직 가진 실행만 할 수 있다.
 *
 * @param externalEffect 테스트만 바꾼다
 */
@Transactional
class JobCompletion(
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val leaseTtl: Duration,
    private val externalEffect: (JobType) -> Boolean = JobType::externalEffect,
) {
    /** false 면 lease 를 잃었다. 예외면 늘어났는지 알 수 없다. */
    fun heartbeat(job: AcceptedJob): Boolean = jobs.extendLease(job, leaseTtl)

    /** 상태, 시도, 결과 이벤트를 함께 커밋한다. false 면 lease 를 잃어 아무것도 쓰지 않았다. */
    fun succeed(job: AcceptedJob): Boolean {
        val done = jobs.finish(job, AttemptEnd.SUCCEEDED) ?: return false
        outbox.appendResult(done, causationId = job.commandEventId)
        return true
    }

    /**
     * [failure] 를 분류해 상태와 시도에 적고, 더 시도하지 않으면 결과 이벤트도 함께 커밋한다.
     * 다시 시도하면 [RetryableJobException.onRetry] 도 함께 커밋한다.
     *
     * 적은 상태를 돌려준다. null 이면 lease 를 잃어 아무것도 쓰지 않았다.
     */
    fun fail(job: AcceptedJob, failure: Throwable): JobStatus? {
        val end = attemptEnd(failure, externalEffect(job.type), job.attempt, job.maxAttempts)
        val ended = jobs.finish(job, end) ?: return null
        if (ended.status == JobStatus.FAILED) outbox.appendResult(ended, causationId = job.commandEventId)
        if (ended.status == JobStatus.RETRY_WAIT) (failure as? RetryableJobException)?.onRetry?.invoke()
        return ended.status
    }
}
