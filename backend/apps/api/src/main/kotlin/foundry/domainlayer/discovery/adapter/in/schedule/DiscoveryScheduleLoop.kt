package foundry.domainlayer.discovery.adapter.`in`.schedule

import foundry.domainlayer.discovery.application.service.DiscoverySchedule
import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 스레드 하나로 시각이 지난 채널을 찾는다. 프로세스를 여러 개 띄워도 채널의 하루에 하나만 접수된다. */
class DiscoveryScheduleLoop(private val schedule: DiscoverySchedule, private val interval: Duration) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var executor: ScheduledExecutorService? = null

    override fun start() {
        executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "discovery-schedule") }.apply {
            scheduleWithFixedDelay(::startDue, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS)
        }
    }

    /** 진행 중인 접수까지만 기다린다. 중단된 접수는 롤백돼 다음에 다시 한다. */
    override fun stop() {
        val stopping = executor ?: return
        stopping.shutdown()
        if (!stopping.awaitTermination(10, TimeUnit.SECONDS)) stopping.shutdownNow()
        executor = null
    }

    override fun isRunning() = executor != null

    private fun startDue() {
        try {
            schedule.startDue()
        } catch (failure: Throwable) {
            // 밖으로 던지면 executor 가 다음 주기부터 조용히 돌지 않는다
            log.warn("예약한 소재 수집을 찾지 못했습니다. 다음 주기에 다시 합니다 cause={}", failure.kinds())
        }
    }
}
