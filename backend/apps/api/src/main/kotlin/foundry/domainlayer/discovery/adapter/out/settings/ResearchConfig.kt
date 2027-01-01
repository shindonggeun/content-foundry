package foundry.domainlayer.discovery.adapter.out.settings

import foundry.domainlayer.discovery.application.port.out.ResearchAcceptance
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/** [accept] 가 비어 있으면 꺼진 것이다. true 나 false 로 읽을 수 없으면 기동하지 않는다. */
@ConfigurationProperties("foundry.research")
class ResearchProperties(val accept: Boolean?)

@Configuration(proxyBeanMethods = false)
@Profile("api | worker")
@EnableConfigurationProperties(ResearchProperties::class)
class ResearchConfig {
    @Bean
    fun researchAcceptance(properties: ResearchProperties) = ResearchAcceptance { properties.accept == true }
}
