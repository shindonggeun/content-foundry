package foundry.adapter.kafka

import foundry.application.kinds
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.common.serialization.StringDeserializer
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.kafka.KafkaException
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.listener.AcknowledgingMessageListener
import org.springframework.kafka.listener.CommonContainerStoppingErrorHandler
import org.springframework.kafka.listener.CommonDelegatingErrorHandler
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.util.backoff.FixedBackOff
import java.time.Duration

/** worker 와 orchestrator 가 함께 쓰는 구독 설정. 레코드를 하나씩 읽고 [listener] 가 확정한다. */
internal fun listenerContainer(
    kafka: KafkaSettings,
    topicSuffix: String,
    consumerRole: String,
    listener: AcknowledgingMessageListener<String, String>,
): KafkaMessageListenerContainer<String, String> {
    val consumers = DefaultKafkaConsumerFactory(
        mapOf<String, Any>(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
            ConsumerConfig.GROUP_ID_CONFIG to kafka.group(consumerRole),
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
            // 기본값 latest 는 첫 구독 전에 발행된 레코드를 건너뛴다
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
            ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG to false,
            // 2 이상이면 실패가 같은 poll 의 다른 파티션 레코드까지 되돌려, 재시도하는 동안 그 파티션도 멈춘다.
            // 마지막 자리를 잡은 명령 뒤에 자리 없는 명령이 같은 poll 로 따라올 수도 있다
            ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 1,
        ),
        StringDeserializer(),
        StringDeserializer(),
    )
    val properties = ContainerProperties(kafka.topic(topicSuffix)).apply {
        setMessageListener(listener)
        ackMode = ContainerProperties.AckMode.MANUAL_IMMEDIATE
        isSyncCommits = true
        // 기본값 60초는 lease 와 같아, 확정이 늦으면 시작하기도 전에 lease 가 만료된다
        syncCommitTimeout = Duration.ofSeconds(10)
        // 정하지 않으면 인증이나 권한 오류에 컨테이너가 끝난다
        setAuthExceptionRetryInterval(Duration.ofSeconds(30))
        isAsyncAcks = false
        isStopImmediate = true
    }
    return KafkaMessageListenerContainer(consumers, properties).apply {
        setBeanName(consumerRole)
        commonErrorHandler = neverSkipping(LoggerFactory.getLogger(listener.javaClass))
    }
}

/**
 * 어떤 실패도 레코드를 넘기지 않는다. 봉투 결함은 컨테이너를 멈추고, 나머지는 성공할 때까지 다시 처리한다.
 * 기본 DefaultErrorHandler 는 몇 번 실패한 레코드를 넘기고, 다음 레코드의 ACK 가 그 offset 까지 확정한다.
 */
private fun neverSkipping(log: Logger): CommonErrorHandler {
    val retrying = DefaultErrorHandler(FixedBackOff(5_000, FixedBackOff.UNLIMITED_ATTEMPTS)).apply {
        // 기본 분류는 ClassCastException 같은 예외를 재시도 없이 넘긴다
        setClassifications(emptyMap(), true)
        // 컨테이너는 재시도의 원인을 로그에 남기지 않는다
        setRetryListeners({ record, failure, _ ->
            log.warn(
                "레코드를 처리하지 못해 다시 시도합니다 record={}-{}@{} cause={}",
                record.topic(), record.partition(), record.offset(), failure?.kinds(),
            )
        })
    }
    val stopping = CommonContainerStoppingErrorHandler().apply {
        // 원인은 listener 가 이미 남겼다
        setLogLevel(KafkaException.Level.DEBUG)
    }
    return CommonDelegatingErrorHandler(retrying).apply { addDelegate(RejectedEnvelopeException::class.java, stopping) }
}
