package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.error.kinds
import foundry.global.logging.withLogContext
import org.slf4j.LoggerFactory
import org.springframework.transaction.annotation.Transactional
import java.time.Duration

/**
 * Kafka 가 다시 깨워 주지 않는 작업을 DB 에서 찾아 움직인다. Kafka 는 부르지 않고 상태와 outbox 만 함께 커밋한다.
 *
 * 메서드마다 한 묶음을 처리하고 바꾼 작업을 돌려준다. [BATCH_SIZE] 개면 더 남아 있을 수 있다.
 *
 * @param externalEffect 테스트만 바꾼다. 외부 효과가 있는 종류가 아직 없다
 */
@Transactional
class JobRecovery(
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val joinGrace: Duration,
    externalEffect: (JobType) -> Boolean = JobType::externalEffect,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val externalEffects = JobType.entries.filter(externalEffect).toSet()

    /** 다시 시도할 시각이 된 작업에 새 명령을 낸다. */
    fun releaseDueRetries(): List<Job> = jobs.releaseDueRetries(BATCH_SIZE).announce()

    /** worker 가 죽거나 결과를 적지 못해 lease 가 만료된 작업을 회수한다. */
    fun reclaimExpired(): List<Job> = jobs.reclaimExpired(externalEffects, BATCH_SIZE).announce()

    /** 결과 이벤트를 잃어 열리지 못한 작업을 연다. 정상 결합([JobJoin])을 앞지르지 않게 [joinGrace] 만큼 기다린다. */
    fun releaseWaiting(): List<Job> = jobs.releaseWaiting(joinGrace, BATCH_SIZE).announce()

    /** 하나라도 넣지 못하면 묶음 전체가 되돌아가고 다음 주기에도 같다. 어느 작업이 막는지는 이 로그로만 알 수 있다. */
    private fun List<Job>.announce() = onEach { job ->
        try {
            if (job.status == JobStatus.READY) outbox.appendCommand(job)
            if (job.status == JobStatus.FAILED) outbox.appendResult(job)
        } catch (failure: Throwable) {
            withLogContext(job.traceId, job.id, job.revision?.contentId) {
                log.error("이벤트를 넣지 못해 묶음을 되돌립니다 jobId={} cause={}", job.id, failure.kinds())
            }
            throw failure
        }
    }

    companion object {
        const val BATCH_SIZE = 20
    }
}
