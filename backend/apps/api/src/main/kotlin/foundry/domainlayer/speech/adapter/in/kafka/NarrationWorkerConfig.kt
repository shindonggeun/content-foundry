package foundry.domainlayer.speech.adapter.`in`.kafka

import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.speech.application.service.NarrationLineGenerator
import foundry.domainlayer.speech.application.service.NarrationLineHandler
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

@Configuration(proxyBeanMethods = false)
@Profile("worker")
class NarrationWorkerConfig {
    /**
     * 저장소가 설정되지 않았으면 등록하지 않는다. 구독하면 명령을 모두 받아 실패로 끝내고, 사람이 작업마다 다시 열어야 한다.
     * null 은 `ObjectProvider<JobHandler>` 에서 빠져 구독도 생기지 않는다(WorkerConfig).
     */
    @Bean
    fun narrationLineHandler(files: GeneratedAssets, generator: NarrationLineGenerator): NarrationLineHandler? {
        if (files.enabled) return NarrationLineHandler(generator)
        LoggerFactory.getLogger(javaClass).info("저장소가 설정되지 않아 줄 음성 작업을 받지 않습니다")
        return null
    }
}
