package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.adapter.out.kafka.DeadLetterPublisher
import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.JobJoin
import foundry.domainlayer.job.domain.model.WorkflowEvents
import foundry.global.kafka.KafkaSettings
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import tools.jackson.databind.json.JsonMapper

/** 결과 이벤트 구독. 시작과 정지는 Spring 이 맡는다. */
@Configuration(proxyBeanMethods = false)
@Profile("orchestrator")
@EnableConfigurationProperties(KafkaSettings::class)
class JoinConfig {
    @Bean
    fun jobJoin(jobs: JobStore, inbox: InboxStore, outbox: OutboxStore) = JobJoin(jobs, inbox, outbox)

    @Bean
    fun workflowEventContainer(
        kafka: KafkaSettings,
        json: JsonMapper,
        join: JobJoin,
        deadLetters: DeadLetterPublisher,
        metrics: JobMetrics,
    ): KafkaMessageListenerContainer<String, String> {
        val deadLetter = metrics.deadLettering(WorkflowEvents.CONSUMER_ROLE, deadLetters::publish)
        return workflowEventContainer(kafka, WorkflowEventListener(json, deadLetter, join::handle))
    }
}
