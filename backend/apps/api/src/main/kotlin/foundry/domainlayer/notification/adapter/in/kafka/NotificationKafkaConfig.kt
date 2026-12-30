package foundry.domainlayer.notification.adapter.`in`.kafka

import foundry.domainlayer.notification.application.service.NotificationIntake
import foundry.domainlayer.notification.domain.model.NOTIFICATION_ROLE
import foundry.domainlayer.notification.domain.model.NOTIFICATION_TOPIC
import foundry.global.error.kinds
import foundry.global.kafka.KafkaSettings
import io.micrometer.core.instrument.MeterRegistry
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.common.serialization.StringDeserializer
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.listener.AcknowledgingMessageListener
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.util.backoff.FixedBackOff
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

@Configuration(proxyBeanMethods = false)
@Profile("orchestrator")
@EnableConfigurationProperties(KafkaSettings::class)
class NotificationKafkaConfig {
    @Bean
    fun notificationContainer(kafka: KafkaSettings, intake: NotificationIntake, json: JsonMapper, registry: MeterRegistry) =
        notificationContainer(kafka, NotificationListener(intake, json, registry))
}

/** 설정의 이유는 `listenerContainer` 와 같다. */
internal fun notificationContainer(
    kafka: KafkaSettings,
    listener: AcknowledgingMessageListener<String, String>,
): KafkaMessageListenerContainer<String, String> {
    val consumers = DefaultKafkaConsumerFactory(
        mapOf<String, Any>(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
            ConsumerConfig.GROUP_ID_CONFIG to kafka.group(NOTIFICATION_ROLE),
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
            ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG to false,
            ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 1,
        ),
        StringDeserializer(),
        StringDeserializer(),
    )
    val properties = ContainerProperties(kafka.topic(NOTIFICATION_TOPIC)).apply {
        setMessageListener(listener)
        ackMode = ContainerProperties.AckMode.MANUAL_IMMEDIATE
        isSyncCommits = true
        syncCommitTimeout = Duration.ofSeconds(10)
        setAuthExceptionRetryInterval(Duration.ofSeconds(30))
        isAsyncAcks = false
        isStopImmediate = true
    }
    return KafkaMessageListenerContainer(consumers, properties).apply {
        setBeanName(NOTIFICATION_ROLE)
        commonErrorHandler = retryingForever()
    }
}

/** 여기까지 온 실패는 DB 를 쓸 수 없는 경우다. 레코드를 넘기지 않고 성공할 때까지 다시 처리한다. */
private fun retryingForever(): CommonErrorHandler {
    val log = LoggerFactory.getLogger(NotificationListener::class.java)
    return DefaultErrorHandler(FixedBackOff(5_000, FixedBackOff.UNLIMITED_ATTEMPTS)).apply {
        // 기본 분류는 ClassCastException 같은 예외를 재시도 없이 넘긴다
        setClassifications(emptyMap(), true)
        setRetryListeners({ record, failure, _ ->
            log.warn(
                "알림 요청을 처리하지 못해 다시 시도합니다 record={}-{}@{} cause={}",
                record.topic(), record.partition(), record.offset(), failure?.kinds(),
            )
        })
    }
}
