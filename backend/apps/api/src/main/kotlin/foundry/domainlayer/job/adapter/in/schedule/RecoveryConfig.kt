package foundry.domainlayer.job.adapter.`in`.schedule

import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.JobRecovery
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.time.Duration

@ConfigurationProperties("foundry.recovery")
class RecoverySettings(val pollInterval: Duration, val joinInterval: Duration, val joinGrace: Duration)

@Configuration(proxyBeanMethods = false)
@Profile("orchestrator")
@EnableConfigurationProperties(RecoverySettings::class)
class RecoveryConfig {
    @Bean
    fun jobRecovery(jobs: JobStore, outbox: OutboxStore, settings: RecoverySettings) =
        JobRecovery(jobs, outbox, settings.joinGrace)

    @Bean
    fun jobRecoveryLoop(recovery: JobRecovery, settings: RecoverySettings, metrics: JobMetrics) =
        JobRecoveryLoop(recovery, settings, metrics)
}
