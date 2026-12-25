package foundry.adapter.kafka

import foundry.application.job.InboxStore
import foundry.application.job.JobAcceptance
import foundry.application.job.JobExecutor
import foundry.application.job.JobStore
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.common.serialization.StringDeserializer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.kafka.KafkaException
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.listener.CommonContainerStoppingErrorHandler
import org.springframework.kafka.listener.CommonDelegatingErrorHandler
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.kafka.listener.MessageListenerContainer
import org.springframework.util.backoff.FixedBackOff
import tools.jackson.databind.json.JsonMapper
import java.lang.management.ManagementFactory
import java.time.Duration

@ConfigurationProperties("foundry.worker")
class WorkerSettings(val leaseTtl: Duration)

@Configuration(proxyBeanMethods = false)
@Profile("worker")
@EnableConfigurationProperties(KafkaSettings::class, WorkerSettings::class)
class WorkerConfig {
    /** worker_id 는 운영자가 프로세스를 찾는 값이다(pid@host). 소유권은 lease token 으로만 판단한다. */
    @Bean
    fun jobAcceptance(jobs: JobStore, inbox: InboxStore, settings: WorkerSettings) =
        JobAcceptance(jobs, inbox, ManagementFactory.getRuntimeMXBean().name.take(100), settings.leaseTtl)

    /** 실행기가 없는 토픽은 구독하지 않는다. 구독하면 수락만 하고 실행하지 못해 작업이 RUNNING 으로 남는다. */
    @Bean
    fun jobCommandContainers(
        kafka: KafkaSettings,
        acceptance: JobAcceptance,
        json: JsonMapper,
        executors: ObjectProvider<JobExecutor>,
    ) = JobCommandContainers(
        executors.map { jobCommandContainer(kafka, JobCommandListener(it, json, acceptance::accept)) },
    )
}

class JobCommandContainers(val containers: List<MessageListenerContainer>) : SmartLifecycle {
    override fun start() = containers.forEach { it.start() }

    override fun stop() = containers.forEach { it.stop() }

    override fun isRunning() = containers.any { it.isRunning }
}

internal fun jobCommandContainer(
    kafka: KafkaSettings,
    listener: JobCommandListener,
): KafkaMessageListenerContainer<String, String> {
    val consumers = DefaultKafkaConsumerFactory(
        mapOf<String, Any>(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
            ConsumerConfig.GROUP_ID_CONFIG to kafka.group(listener.type.consumerRole),
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
            // 기본값 latest 는 첫 구독 전에 발행된 명령을 건너뛴다
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
            ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG to false,
            // 2 이상이면 실패가 같은 poll 의 다른 파티션 레코드까지 되돌려, 재시도하는 동안 그 파티션도 멈춘다
            ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 1,
        ),
        StringDeserializer(),
        StringDeserializer(),
    )
    val properties = ContainerProperties(kafka.topic(listener.type.topicSuffix)).apply {
        setMessageListener(listener)
        ackMode = ContainerProperties.AckMode.MANUAL_IMMEDIATE
        isSyncCommits = true
        // 기본값 60초는 lease 와 같아, 늦게 확정된 작업이 만료된 lease 로 실행될 수 있다
        syncCommitTimeout = Duration.ofSeconds(10)
        // 정하지 않으면 인증이나 권한 오류에 컨테이너가 끝난다
        setAuthExceptionRetryInterval(Duration.ofSeconds(30))
        isAsyncAcks = false
        isStopImmediate = true
    }
    return KafkaMessageListenerContainer(consumers, properties).apply {
        setBeanName(listener.type.consumerRole)
        commonErrorHandler = neverSkipping()
    }
}

/**
 * 어떤 실패도 레코드를 넘기지 않는다. 봉투 결함은 컨테이너를 멈추고, 나머지는 성공할 때까지 다시 처리한다.
 * 기본 DefaultErrorHandler 는 몇 번 실패한 레코드를 넘기고, 다음 레코드의 ACK 가 그 offset 까지 확정한다.
 */
private fun neverSkipping(): CommonErrorHandler {
    val log = LoggerFactory.getLogger(JobCommandListener::class.java)
    val retrying = DefaultErrorHandler(FixedBackOff(5_000, FixedBackOff.UNLIMITED_ATTEMPTS)).apply {
        // 기본 분류는 ClassCastException 같은 예외를 재시도 없이 넘긴다
        setClassifications(emptyMap(), true)
        // 컨테이너는 재시도의 원인을 로그에 남기지 않는다
        setRetryListeners({ record, failure, _ ->
            log.warn(
                "명령을 처리하지 못해 다시 시도합니다 record={}-{}@{} cause={}",
                record.topic(), record.partition(), record.offset(), failure?.kinds(),
            )
        })
    }
    val stopping = CommonContainerStoppingErrorHandler().apply {
        // 원인은 JobCommandListener 가 이미 남겼다
        setLogLevel(KafkaException.Level.DEBUG)
    }
    return CommonDelegatingErrorHandler(retrying).apply { addDelegate(RejectedCommandException::class.java, stopping) }
}
