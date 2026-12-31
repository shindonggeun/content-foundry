package foundry.domainlayer.speech.adapter.`in`.web

import foundry.domainlayer.speech.application.service.NarrationJobSettings
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/** [jobsEnabled] 가 비어 있으면 꺼진 것이다. true 나 false 로 읽을 수 없으면 기동하지 않는다. */
@ConfigurationProperties("foundry.narration")
class NarrationProperties(val jobsEnabled: Boolean?)

@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(NarrationProperties::class)
internal class NarrationJobConfig {
    @Bean
    fun narrationJobSettings(properties: NarrationProperties) = NarrationJobSettings(acceptsNew = properties.jobsEnabled == true)
}
