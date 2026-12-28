package foundry.adapter.provider

import foundry.adapter.metrics.CallTarget
import foundry.adapter.metrics.ExternalCallMetrics
import foundry.adapter.metrics.MeteredProvider
import foundry.application.provider.ProviderPort
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/** 실제 공급사는 P4 승인 뒤 추가한다. 없는 값을 적으면 기동하지 않는다. */
enum class ProviderMode { FAKE }

/** 기본값을 두지 않는다. `PROVIDER_MODE` 가 없으면 기동하지 않는다. */
@ConfigurationProperties("foundry.provider")
data class ProviderProperties(val mode: ProviderMode)

@Configuration(proxyBeanMethods = false)
@Profile("worker")
@EnableConfigurationProperties(ProviderProperties::class)
class ProviderConfig {
    @Bean
    fun providerPort(properties: ProviderProperties, calls: ExternalCallMetrics): ProviderPort = when (properties.mode) {
        ProviderMode.FAKE -> MeteredProvider(FakeProvider(), CallTarget.PROVIDER_FAKE, calls)
    }
}
