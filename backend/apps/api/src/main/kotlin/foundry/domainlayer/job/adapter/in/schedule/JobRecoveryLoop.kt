package foundry.domainlayer.job.adapter.`in`.schedule

import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.domainlayer.job.domain.model.Job
import foundry.global.error.kinds
import foundry.global.logging.withLogContext
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 스레드 하나로 멈춘 작업을 찾는다. 프로세스를 여러 개 띄워도 한 작업은 한 번만 바뀐다. */
class JobRecoveryLoop(
    private val recovery: JobRecovery,
    private val settings: RecoverySettings,
    metrics: JobMetrics,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    // 돌아왔으면 커밋된 것이라 되돌아간 묶음은 세지 않는다
    private val releaseDueRetries = metrics.retrying(recovery::releaseDueRetries)
    private val reclaimExpired = metrics.reclaiming(recovery::reclaimExpired)

    @Volatile
    private var executor: ScheduledExecutorService? = null

    /** 하나가 계속 실패해도 나머지는 돌도록 따로 예약한다. */
    override fun start() {
        executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "job-recovery") }.apply {
            every(settings.pollInterval, "다시 시도할 작업", releaseDueRetries)
            every(settings.pollInterval, "lease 가 만료된 작업", reclaimExpired)
            every(settings.joinInterval, "열리지 못한 작업", recovery::releaseWaiting)
        }
    }

    /** 진행 중인 묶음까지만 기다린다. 중단된 묶음은 롤백돼 다음에 다시 잡힌다. */
    override fun stop() {
        val stopping = executor ?: return
        stopping.shutdown()
        if (!stopping.awaitTermination(10, TimeUnit.SECONDS)) stopping.shutdownNow()
        executor = null
    }

    override fun isRunning() = executor != null

    private fun ScheduledExecutorService.every(interval: Duration, target: String, recover: () -> List<Job>) {
        scheduleWithFixedDelay({ drain(target, recover) }, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS)
    }

    private fun drain(target: String, recover: () -> List<Job>) {
        try {
            do {
                val changed = recover()
                changed.forEach { job ->
                    withLogContext(job.traceId, job.id, job.revision?.contentId) {
                        log.info("{}을 처리했습니다 jobId={} status={} generation={}", target, job.id, job.status, job.dispatchGeneration)
                    }
                }
            } while (changed.size == JobRecovery.BATCH_SIZE && executor?.isShutdown == false)
        } catch (failure: Throwable) {
            // 밖으로 던지면 executor 가 다음 주기부터 조용히 돌지 않는다
            log.warn("{}을 처리하지 못했습니다. 다음 주기에 다시 합니다 cause={}", target, failure.kinds())
        }
    }
}
