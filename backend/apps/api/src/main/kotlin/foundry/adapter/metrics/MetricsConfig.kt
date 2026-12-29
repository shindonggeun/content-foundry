package foundry.adapter.metrics

import foundry.adapter.persistence.JdbcWorkflowStats
import foundry.global.error.kinds
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.net.InetAddress
import java.time.Duration

/** [port] 가 없으면 포트를 열지 않고 상태 표본도 읽지 않는다. 0 이면 빈 포트를 고른다. */
@ConfigurationProperties("foundry.metrics")
class MetricsSettings(val port: Int?, bindAddress: String, allowedHosts: List<String>, val stateInterval: Duration) {
    val address: InetAddress
    val allowedHosts = allowedHosts.map { it.trim().lowercase() }.toSet()

    init {
        require(port == null || port in 0..65535) { "METRICS_PORT 는 0~65535 이어야 합니다" }
        // 이름을 넘기면 DNS 를 조회해 뜻하지 않은 주소에 열 수 있다
        require(IP.matches(bindAddress)) { "METRICS_BIND_ADDRESS 에는 IP 주소만 적습니다" }
        address = InetAddress.getByName(bindAddress)
        require(this.allowedHosts.isNotEmpty() && this.allowedHosts.all(HOST::matches)) {
            "METRICS_ALLOWED_HOSTS 에는 포트와 스킴을 뺀 Host 이름만 적습니다"
        }
        require(stateInterval >= Duration.ofSeconds(1)) { "foundry.metrics.state-interval 은 1초 이상이어야 합니다" }
    }

    private companion object {
        val IP = Regex("""\d{1,3}(\.\d{1,3}){3}|[0-9A-Fa-f:]*:[0-9A-Fa-f:.]*""")
        val HOST = Regex("[a-z0-9]([a-z0-9.-]*[a-z0-9])?")
    }
}

/** `foundry_*` 미터는 이 패키지에서만 만든다. 이름과 라벨 규칙은 `docs/observability.md` 에 있다. cli 는 재지 않는다. */
@Configuration(proxyBeanMethods = false)
@Profile("!cli")
@EnableConfigurationProperties(MetricsSettings::class)
class MetricsConfig {
    @Bean
    fun jobMetrics(registry: MeterRegistry) = JobMetrics(registry)

    @Bean
    fun externalCallMetrics(registry: MeterRegistry) = ExternalCallMetrics(registry)

    @Bean
    fun metricsServer(settings: MetricsSettings, registry: PrometheusMeterRegistry) = MetricsServer(settings, registry::scrape)

    @Bean
    @Profile("orchestrator")
    fun workflowStateGauges(settings: MetricsSettings, registry: MeterRegistry, stats: JdbcWorkflowStats) =
        WorkflowStateGauges(settings, registry, stats::read)
}

/** 라벨 값. 코드에 있는 enum 만 쓴다. */
internal val Enum<*>.label: String get() = name.lowercase()

/** 기록이 실패해도 재고 있는 일은 그대로 간다. */
internal inline fun recording(record: () -> Unit) = try {
    record()
} catch (failure: Exception) {
    LoggerFactory.getLogger(MetricsConfig::class.java).warn("지표를 기록하지 못했습니다 cause={}", failure.kinds())
}
