package foundry.adapter.kafka

import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.springframework.beans.factory.DisposableBean
import org.springframework.context.annotation.Profile
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.ProducerListener
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

/** broker 가 받았는지 확인하지 못했다. offset 을 그대로 두고 같은 레코드를 다시 받는다. */
class DeadLetterNotConfirmedException(cause: Exception) : RuntimeException("DLT 발행을 확인하지 못했습니다", cause)

/**
 * 봉투에 결함이 있는 레코드를 원본 토픽의 `.dlt` 로 옮긴다. 업무 실패는 옮기지 않는다(ADR-046).
 *
 * 어느 작업의 것인지 알 수 없어 본문은 받은 그대로 보내고, 원인은 헤더에 필드 이름으로만 적는다. 연결은 처음 보낼 때 만든다.
 */
@Component
@Profile("worker | orchestrator")
class DeadLetterPublisher(kafka: KafkaSettings) : DisposableBean {
    private val producers = DefaultKafkaProducerFactory(
        mapOf<String, Any>(
            ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
            ProducerConfig.ACKS_CONFIG to "all",
            ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to true,
            ProducerConfig.LINGER_MS_CONFIG to 0,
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

    /** broker 가 받은 것을 확인한 뒤에 돌아온다. */
    fun publish(record: ConsumerRecord<String, String>, consumerRole: String, field: String) {
        val letter = ProducerRecord(record.topic() + ".dlt", record.key(), record.value())
        mapOf(
            "dlt-original-topic" to record.topic(),
            "dlt-original-partition" to record.partition(),
            "dlt-original-offset" to record.offset(),
            "dlt-original-timestamp" to record.timestamp(),
            "dlt-consumer-role" to consumerRole,
            "dlt-reason" to if (field == "schemaVersion") "UNSUPPORTED_VERSION" else "ENVELOPE_INVALID",
            "dlt-field" to field,
        ).forEach { (name, value) -> letter.headers().add(name, "$value".toByteArray()) }
        try {
            // delivery.timeout.ms 안에 끝난다
            template.send(letter).get(30, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            throw DeadLetterNotConfirmedException(failure)
        }
    }

    override fun destroy() = producers.destroy()
}
