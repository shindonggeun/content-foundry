package foundry.domainlayer.job.adapter.`in`.schedule

import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.application.service.AutoPause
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

/** 스레드 하나로 멈춘 작업과 정지할 채널을 찾는다. 프로세스를 여러 개 띄워도 작업과 채널은 한 번만 바뀐다. */
class JobRecoveryLoop(
    private val recovery: JobRecovery,
    private val autoPause: AutoPause,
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
            every(settings.pollInterval) { drain("다시 시도할 작업", releaseDueRetries) }
            every(settings.pollInterval) { drain("lease 가 만료된 작업", reclaimExpired) }
            every(settings.pollInterval, ::pauseChannels)
            every(settings.joinInterval) { drain("열리지 못한 작업", recovery::releaseWaiting) }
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

    private fun ScheduledExecutorService.every(interval: Duration, scan: () -> Unit) {
        scheduleWithFixedDelay(scan, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS)
    }

    /**
     * 외부 요청을 보내고 있는 채널은 끝나기를 기다리다 시간을 넘길 수 있다. 그러면 나머지는 다음 주기로 미뤄 재시도와 회수가
     * 채널 수만큼 늦지 않게 한다. 같은 채널이 매번 앞을 막지 않도록 순서를 섞는다.
     */
    private fun pauseChannels() {
        try {
            for (found in autoPause.findCauses().shuffled()) {
                if (executor?.isShutdown != false) return
                val cause = autoPause.pause(found.channelId) ?: continue
                log.warn(
                    "채널의 자동 제작을 정지했습니다 channelId={} reason={} jobs={} jobType={} errorCode={}",
                    cause.channelId, cause.reason, cause.jobs, cause.jobType, cause.errorCode,
                )
            }
        } catch (failure: Throwable) {
            log.warn("정지할 채널을 처리하지 못했습니다. 다음 주기에 다시 합니다 cause={}", failure.kinds())
        }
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
