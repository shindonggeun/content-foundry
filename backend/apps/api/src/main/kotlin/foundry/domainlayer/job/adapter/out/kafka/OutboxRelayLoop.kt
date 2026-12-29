package foundry.domainlayer.job.adapter.out.kafka

import foundry.domainlayer.job.application.service.OutboxRelay
import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 스레드 하나로 outbox 를 비운다. 프로세스를 여러 개 띄워도 행은 claim 으로 나뉜다. */
class OutboxRelayLoop(private val relay: OutboxRelay, private val settings: RelaySettings) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var executor: ScheduledExecutorService? = null

    override fun start() {
        val interval = settings.pollInterval.toMillis()
        executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "outbox-relay") }
            .apply { scheduleWithFixedDelay(::drain, interval, interval, TimeUnit.MILLISECONDS) }
    }

    /** 진행 중인 묶음까지만 기다린다. SENT 로 적지 못한 행은 claim 이 만료된 뒤 다시 나간다. */
    override fun stop() {
        val stopping = executor ?: return
        stopping.shutdown()
        if (!stopping.awaitTermination(10, TimeUnit.SECONDS)) stopping.shutdownNow()
        executor = null
    }

    override fun isRunning() = executor != null

    private fun drain() {
        try {
            while (relay.publishDue() == settings.batchSize && executor?.isShutdown == false) Unit
        } catch (failure: Throwable) {
            // 밖으로 던지면 executor 가 다음 주기부터 조용히 돌지 않는다
            log.warn("outbox 를 처리하지 못했습니다. 다음 주기에 다시 합니다 cause={}", failure.kinds())
        }
    }
}
