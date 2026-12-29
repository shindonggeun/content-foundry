package foundry.domainlayer.job.adapter.out.kafka

import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.application.port.out.EventPublisher
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.OutboxRelay
import foundry.global.kafka.KafkaSettings
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.time.Duration

@ConfigurationProperties("foundry.relay")
class RelaySettings(val pollInterval: Duration, val batchSize: Int, val claimTtl: Duration) {
    init {
        // 0 이면 빈 묶음도 가득 찬 것으로 보고 쉬지 않고 돈다
        require(batchSize > 0) { "foundry.relay.batch-size 는 1 이상이어야 합니다" }
    }
}

@Configuration(proxyBeanMethods = false)
@Profile("orchestrator")
@EnableConfigurationProperties(KafkaSettings::class, RelaySettings::class)
class RelayConfig {
    @Bean
    fun eventPublisher(kafka: KafkaSettings) = KafkaEventPublisher(kafka)

    @Bean
    fun outboxRelayLoop(outbox: OutboxStore, publisher: EventPublisher, settings: RelaySettings, metrics: JobMetrics) =
        OutboxRelayLoop(OutboxRelay(outbox, metrics.publishing(publisher), settings.batchSize, settings.claimTtl), settings)
}
