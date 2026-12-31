package foundry.domainlayer.job.adapter.`in`.kafka

import org.apache.kafka.common.Metric
import org.apache.kafka.common.MetricName
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.kafka.listener.MessageListenerContainer
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** P2-64. 받는 종류가 늘어도 구독을 멈추는 시간은 늘지 않는다. */
class JobCommandContainersTest {
    /** 멈추라는 말을 듣고도 [finish] 를 부를 때까지 끝나지 않는 구독. */
    private class Busy(private val stopping: (Busy) -> Unit = {}) : MessageListenerContainer {
        private var finished: Runnable? = null

        override fun setupMessageListener(messageListener: Any) = Unit

        override fun start() = Unit

        override fun stop() = error("하나씩 기다린다")

        override fun stop(callback: Runnable) {
            finished = callback
            stopping(this)
        }

        override fun isRunning() = true

        override fun metrics(): Map<String, Map<MetricName, Metric>> = emptyMap()

        fun finish() = checkNotNull(finished).run()
    }

    @Test
    fun `every subscription is told to stop before any is waited for`() {
        val told = mutableListOf<Busy>()
        val containers = List(3) { Busy { told += it; if (told.size == 3) told.forEach(Busy::finish) } }
        assertTrue(measureTime { JobCommandContainers(containers).stop() } < 5.seconds)
        assertEquals(containers, told)
    }

    /** 배포의 종료 유예 90초에서 실행 중인 작업 20초와 토큰 갱신 35초를 뺀 만큼 안에 끝난다. */
    @Test
    fun `subscriptions that do not end are waited for once`() {
        val took = measureTime { JobCommandContainers(List(3) { Busy() }).stop() }
        assertTrue(took in 9.seconds..15.seconds, "$took")
    }
}
