package foundry.domainlayer.notification.adapter.`in`.schedule

import foundry.domainlayer.notification.application.service.PushDispatcher
import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 스레드 하나로 푸시를 보내고 한 시간마다 [purge] 로 오래된 알림을 지운다. 프로세스를 여러 개 띄워도 전송은 claim 으로 나뉜다.
 * [dispatcher] 가 null 이면 푸시가 꺼진 것이다. 알림함은 그대로 쌓이고 정리도 계속한다.
 */
class PushLoop(
    private val dispatcher: PushDispatcher?,
    private val pollInterval: Duration,
    private val purge: () -> Unit,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var executor: ScheduledExecutorService? = null

    override fun start() {
        val interval = pollInterval.toMillis()
        executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "push") }.apply {
            if (dispatcher != null) {
                scheduleWithFixedDelay({ dispatch(dispatcher) }, interval, interval, TimeUnit.MILLISECONDS)
            }
            scheduleWithFixedDelay({ orLog("오래된 알림을 지우지 못했습니다. 다음 주기에 다시 합니다", purge) }, 1, 1, TimeUnit.HOURS)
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
