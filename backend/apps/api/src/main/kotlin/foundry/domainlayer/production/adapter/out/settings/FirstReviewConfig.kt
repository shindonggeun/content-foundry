package foundry.domainlayer.production.adapter.out.settings

import foundry.domainlayer.production.application.port.out.AcceptanceSwitch
import foundry.domainlayer.production.application.port.out.GenerationSwitch
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/** 비어 있으면 꺼진 것이다. true 나 false 로 읽을 수 없으면 기동하지 않는다. */
@ConfigurationProperties("foundry.first-review")
class FirstReviewProperties(val accept: Boolean?, val generate: Boolean?)

@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(FirstReviewProperties::class)
class FirstReviewConfig {
    @Bean
    fun acceptanceSwitch(properties: FirstReviewProperties) = AcceptanceSwitch { properties.accept == true }

    @Bean
    fun generationSwitch(properties: FirstReviewProperties) = GenerationSwitch { properties.generate == true }
}
