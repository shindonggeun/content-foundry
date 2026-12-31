package foundry.domainlayer.job.adapter.`in`.schedule

import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.application.port.out.AutoPauseCauses
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.AutoPause
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.global.audit.AuditStore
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
    fun autoPause(causes: AutoPauseCauses, pauses: ProductionPauseStore, audit: AuditStore) = AutoPause(causes, pauses, audit)

    @Bean
    fun jobRecoveryLoop(recovery: JobRecovery, autoPause: AutoPause, settings: RecoverySettings, metrics: JobMetrics) =
        JobRecoveryLoop(recovery, autoPause, settings, metrics)
}
