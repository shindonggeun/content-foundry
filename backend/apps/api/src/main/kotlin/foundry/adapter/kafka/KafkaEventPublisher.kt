package foundry.adapter.kafka

import foundry.application.job.ClaimedEvent
import foundry.application.job.EventPublisher
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.serialization.StringSerializer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.ProducerListener
import java.time.Duration
import java.util.UUID

class KafkaEventPublisher(private val kafka: KafkaSettings) : EventPublisher, DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)

    private val producers = DefaultKafkaProducerFactory(
        mapOf<String, Any>(
            ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
            ProducerConfig.ACKS_CONFIG to "all",
            ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to true,
            ProducerConfig.LINGER_MS_CONFIG to 0,
            // 이 값들을 늘리면 claim-ttl 도 함께 늘린다(OutboxRelay)
            ProducerConfig.MAX_BLOCK_MS_CONFIG to 5_000,
            ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to 10_000,
            ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to 20_000,
        ),
        StringSerializer(),
        StringSerializer(),
    )

    private val template = KafkaTemplate(producers).apply {
        // 기본 listener 는 실패한 메시지의 key 와 본문을 로그에 적는다
        setProducerListener(object : ProducerListener<String, String> {})
    }

    override fun publish(events: List<ClaimedEvent>, sendWithin: Duration): Set<UUID> {
        val started = System.nanoTime()
        val sending = events.mapNotNull { event ->
            if (System.nanoTime() - started >= sendWithin.toNanos()) return@mapNotNull null
            // 메타데이터를 못 얻으면 기다리지 않고 바로 던진다
            attempt(event) { template.send(kafka.topic(event.topicSuffix), event.partitionKey, event.envelope) }
                ?.let { event to it }
        }
        // delivery.timeout.ms 안에 반드시 끝난다
        return sending.filter { (event, result) -> attempt(event) { result.get() } != null }
            .map { (event, _) -> event.eventId }.toSet()
    }

    private fun <T : Any> attempt(event: ClaimedEvent, action: () -> T): T? = try {
        action()
    } catch (failure: InterruptedException) {
        throw failure
    } catch (failure: Exception) {
        log.warn(
            "이벤트를 발행하지 못했습니다 eventId={} topic={} cause={}",
            event.eventId, kafka.topic(event.topicSuffix), failure.kinds(),
        )
        null
    }

    override fun destroy() = producers.destroy()
}
