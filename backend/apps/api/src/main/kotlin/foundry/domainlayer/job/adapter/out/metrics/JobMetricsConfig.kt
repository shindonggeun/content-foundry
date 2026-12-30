package foundry.domainlayer.job.adapter.out.metrics

import foundry.domainlayer.job.adapter.out.persistence.JdbcWorkflowStats
import foundry.global.metrics.MetricsSettings
import foundry.global.metrics.StateProbe
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/** 작업과 outbox 의 지표. 포트와 주기는 [MetricsSettings] 를 함께 쓴다. */
@Configuration(proxyBeanMethods = false)
@Profile("!cli")
class JobMetricsConfig {
    @Bean
    fun jobMetrics(registry: MeterRegistry) = JobMetrics(registry)

    @Bean
    @Profile("orchestrator")
    fun workflowStateGauges(
        settings: MetricsSettings,
        registry: MeterRegistry,
        stats: JdbcWorkflowStats,
        probes: List<StateProbe>,
    ) = WorkflowStateGauges(settings, registry, stats::read, probes = probes)
}
