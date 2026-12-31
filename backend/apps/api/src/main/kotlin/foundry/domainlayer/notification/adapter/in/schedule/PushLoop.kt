package foundry.domainlayer.notification.adapter.`in`.schedule

import foundry.domainlayer.notification.application.service.PushDispatcher
import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 멈춘 제작을 찾는 주기. 멈춘 지 1분이 지나야 알리므로 더 자주 볼 까닭이 없다. */
private val STOP_SCAN_INTERVAL = Duration.ofSeconds(10)
private val PURGE_INTERVAL = Duration.ofHours(1)

/**
 * 스레드 하나로 푸시를 보내고, [scanStops] 로 멈춘 제작을 알리고, [purge] 로 오래된 알림을 지운다. 프로세스를 여러 개 띄워도 전송은
 * claim 으로 나뉘고 같은 멈춤은 한 번만 알린다. 스레드를 나누면 연결 풀도 늘려야 한다.
 * [dispatcher] 가 null 이면 푸시가 꺼진 것이다. 알림함은 그대로 쌓이고 나머지도 계속한다.
 */
class PushLoop(
    private val dispatcher: PushDispatcher?,
    private val pollInterval: Duration,
    private val scanStops: () -> Unit,
    private val purge: () -> Unit,
    private val stopInterval: Duration = STOP_SCAN_INTERVAL,
    private val purgeInterval: Duration = PURGE_INTERVAL,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var executor: ScheduledExecutorService? = null

    /** 하나가 계속 실패해도 나머지는 돌도록 따로 예약한다. */
    override fun start() {
        executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "push") }.apply {
            if (dispatcher != null) every(pollInterval) { dispatch(dispatcher) }
            every(stopInterval) { orLog("멈춘 제작을 찾지 못했습니다. 다음 주기에 다시 합니다", scanStops) }
            every(purgeInterval) { orLog("오래된 알림을 지우지 못했습니다. 다음 주기에 다시 합니다", purge) }
        }
        if (dispatcher == null) log.info("PUSH_VAPID_* 가 비어 있어 푸시를 보내지 않습니다")
    }

    /** 보내던 하나까지만 기다린다. 결과를 적지 못한 전송은 claim 이 만료된 뒤 다시 나간다. */
    override fun stop() {
        val stopping = executor ?: return
        stopping.shutdown()
        if (!stopping.awaitTermination(10, TimeUnit.SECONDS)) stopping.shutdownNow()
        executor = null
    }

    override fun isRunning() = executor != null

    private fun ScheduledExecutorService.every(interval: Duration, action: () -> Unit) {
        scheduleWithFixedDelay(action, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS)
    }

    private fun dispatch(dispatcher: PushDispatcher) = orLog("푸시를 처리하지 못했습니다. 다음 주기에 다시 합니다") {
        while (dispatcher.dispatchNext() && executor?.isShutdown == false) Unit
    }

    /** 밖으로 던지면 executor 가 다음 주기부터 조용히 돌지 않는다. */
    private fun orLog(message: String, action: () -> Unit) {
        try {
            action()
        } catch (failure: Throwable) {
            log.warn("{} cause={}", message, failure.kinds())
        }
    }
}
