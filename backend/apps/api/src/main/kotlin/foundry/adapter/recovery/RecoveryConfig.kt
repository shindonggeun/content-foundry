package foundry.adapter.recovery

import foundry.adapter.metrics.JobMetrics
import foundry.application.job.JobRecovery
import foundry.application.job.JobStore
import foundry.application.job.OutboxStore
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
