package foundry.domainlayer.job.adapter.out.kafka

import foundry.domainlayer.job.domain.model.DeadLetterReason
import foundry.global.kafka.KafkaSettings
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

/** 토픽과 producer 의 기본 상한 1MiB 에서 헤더 자리를 뺀다. 상한을 넘는 레코드는 다시 보내도 거절돼 파티션을 막는다. */
private const val MAX_LETTER_BYTES = 900 * 1024

/** broker 가 받았는지 확인하지 못했다. offset 을 그대로 두고 같은 레코드를 다시 받는다. */
class DeadLetterNotConfirmedException(cause: Exception) : RuntimeException("DLT 발행을 확인하지 못했습니다", cause)

/**
 * 봉투에 결함이 있는 레코드를 원본 토픽의 `.dlt` 로 옮긴다. 업무 실패는 옮기지 않는다(ADR-046).
 *
 * 어느 작업의 것인지 알 수 없어 본문은 읽은 그대로 보내고, 원인은 헤더에 필드 이름으로만 적는다. [MAX_LETTER_BYTES] 를
 * 넘으면 key 와 본문을 빼고 원본의 위치만 남긴다. 연결은 처음 보낼 때 만든다.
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
        // 깨진 UTF-8 은 문자열로 읽으며 최대 3배가 된다. 받은 크기가 아니라 보낼 크기로 정한다
        val omitted = listOfNotNull(record.key(), record.value()).sumOf { it.toByteArray().size } > MAX_LETTER_BYTES
        val letter = ProducerRecord<String, String>(
            record.topic() + ".dlt", record.key().takeUnless { omitted }, record.value().takeUnless { omitted },
        )
        val headers = mapOf(
            "dlt-original-topic" to record.topic(),
            "dlt-original-partition" to record.partition(),
            "dlt-original-offset" to record.offset(),
            "dlt-original-timestamp" to record.timestamp(),
            "dlt-consumer-role" to consumerRole,
            "dlt-reason" to DeadLetterReason.of(field),
            "dlt-field" to field,
        ) + if (omitted) mapOf("dlt-body" to "OMITTED", "dlt-body-bytes" to record.serializedValueSize()) else emptyMap()
        headers.forEach { (name, value) -> letter.headers().add(name, "$value".toByteArray()) }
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
