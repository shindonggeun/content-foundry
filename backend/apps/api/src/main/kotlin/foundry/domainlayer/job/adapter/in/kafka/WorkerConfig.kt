package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.job.adapter.out.kafka.DeadLetterPublisher
import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.ExecutionSlots
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobRunner
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.kafka.KafkaSettings
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.kafka.listener.MessageListenerContainer
import tools.jackson.databind.json.JsonMapper
import java.lang.management.ManagementFactory
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** [slots] 는 작업 종류마다 동시에 실행할 수 있는 수다. [types] 가 비어 있으면 handler 가 있는 모든 종류를 받는다. */
@ConfigurationProperties("foundry.worker")
class WorkerSettings(
    val leaseTtl: Duration,
    val heartbeatInterval: Duration,
    val slots: Int,
    val shutdownGrace: Duration,
    val types: Set<JobType>,
) {
    init {
        // 0 이면 명령을 받지 못하고 계속 멈춘다
        require(slots > 0) { "foundry.worker.slots 는 1 이상이어야 합니다" }
        // 한 번 실패해도 만료 전에 다시 보낼 수 있어야 한다
        require(heartbeatInterval.isPositive && heartbeatInterval.multipliedBy(3) <= leaseTtl) {
            "foundry.worker.heartbeat-interval 은 0 보다 크고 lease-ttl 의 1/3 이하여야 합니다"
        }
    }
}

/** 이 프로세스가 명령을 받을 작업의 handler. */
class JobHandlers(val all: List<JobHandler>)

@Configuration(proxyBeanMethods = false)
@Profile("worker")
@EnableConfigurationProperties(KafkaSettings::class, WorkerSettings::class)
class WorkerConfig {
    /** worker_id 는 운영자가 프로세스를 찾는 값이다(pid@host). 소유권은 lease token 으로만 판단한다. */
    @Bean
    fun jobAcceptance(
        jobs: JobStore, inbox: InboxStore, approvals: ScriptApprovals, pauses: ProductionPauseStore, settings: WorkerSettings,
    ) = JobAcceptance(jobs, inbox, approvals, pauses, ManagementFactory.getRuntimeMXBean().name.take(100), settings.leaseTtl)

    @Bean
    fun jobCompletion(jobs: JobStore, outbox: OutboxStore, settings: WorkerSettings) =
        JobCompletion(jobs, outbox, settings.leaseTtl)

    /** 적은 종류의 handler 가 없으면 기동하지 않는다. 그대로 뜨면 명령을 받지 않으면서 정상으로 보인다. */
    @Bean
    fun jobHandlers(handlers: ObjectProvider<JobHandler>, settings: WorkerSettings): JobHandlers {
        val all = handlers.toList()
        val missing = settings.types - all.map { it.type }.toSet()
        require(missing.isEmpty()) { "foundry.worker.types 에 적은 종류의 handler 가 없습니다: $missing" }
        return JobHandlers(all.filter { settings.types.isEmpty() || it.type in settings.types })
    }

    /** Spring 은 구독을 멈춘 뒤에 이 빈을 닫는다. */
    @Bean
    fun jobRunner(
        completion: JobCompletion,
        settings: WorkerSettings,
        handlers: JobHandlers,
        metrics: JobMetrics,
    ) = JobRunner(
        heartbeat = metrics.heartbeating(completion::heartbeat),
        succeed = metrics.completing(completion::succeed),
        fail = metrics.failing(completion::fail),
        leaseTtl = settings.leaseTtl,
        heartbeatInterval = settings.heartbeatInterval,
        shutdownGrace = settings.shutdownGrace,
        heartbeatThreads = settings.slots * handlers.all.size,
    )

    /** handler 가 없는 토픽은 구독하지 않는다. 구독하면 수락만 하고 실행하지 못해 작업이 RUNNING 으로 남는다. */
    @Bean
    fun jobCommandContainers(
        kafka: KafkaSettings,
        acceptance: JobAcceptance,
        runner: JobRunner,
        deadLetters: DeadLetterPublisher,
        json: JsonMapper,
        settings: WorkerSettings,
        handlers: JobHandlers,
        metrics: JobMetrics,
    ) = JobCommandContainers(
        handlers.all.map(metrics::running).map { handler ->
            val slots = ExecutionSlots(settings.slots)
            val accept = metrics.accepting(acceptance::accept)
            val deadLetter = metrics.deadLettering(handler.type.consumerRole, deadLetters::publish)
            jobCommandContainer(
                kafka,
                JobCommandListener(handler.type, json, slots, deadLetter, accept) { job, slot ->
                    runner.start(job, handler, slot)
                },
            )
        },
    )
}

class JobCommandContainers(val containers: List<MessageListenerContainer>) : SmartLifecycle {
    override fun start() = containers.forEach { it.start() }

    /** 함께 멈춘다. 차례로 멈추면 종류가 늘 때마다 종료가 10초씩 길어져 배포의 종료 유예를 넘는다. */
    override fun stop() {
        val stopping = CountDownLatch(containers.size)
        containers.forEach { it.stop(stopping::countDown) }
        stopping.await(STOP_WAIT.toSeconds(), TimeUnit.SECONDS)
    }

    override fun isRunning() = containers.any { it.isRunning }

    private companion object {
        /** 컨테이너 하나를 멈출 때의 기본값과 같다. */
        val STOP_WAIT: Duration = Duration.ofSeconds(10)
    }
}

internal fun jobCommandContainer(
    kafka: KafkaSettings,
    listener: JobCommandListener,
): KafkaMessageListenerContainer<String, String> =
    listenerContainer(kafka, listener.type.topicSuffix, listener.type.consumerRole, listener)
        .also { listener.slots.attach(it::pause, it::resume) }
