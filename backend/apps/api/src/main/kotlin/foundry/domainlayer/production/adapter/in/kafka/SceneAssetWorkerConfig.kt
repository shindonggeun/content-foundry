package foundry.domainlayer.production.adapter.`in`.kafka

import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.budget.application.service.ProviderCalls
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.production.application.port.out.SceneAssetStore
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.application.service.SceneAssetHandler
import foundry.domainlayer.provider.application.port.out.ProviderPort
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.transaction.support.TransactionOperations

@Configuration(proxyBeanMethods = false)
@Profile("worker")
class SceneAssetWorkerConfig {
    /**
     * 저장소가 설정되지 않았으면 등록하지 않는다. 구독하면 명령을 받아 모두 실패로 끝낸다.
     * null 은 `ObjectProvider<JobHandler>` 에서 빠져 구독도 생기지 않는다(WorkerConfig).
     */
    @Bean
    fun sceneAssetHandler(
        productions: Productions, scenes: SceneAssetStore, files: GeneratedAssets, provider: ProviderPort, calls: ProviderCalls,
        jobs: JobStore, completion: JobCompletion, transactions: TransactionOperations,
    ): SceneAssetHandler? {
        if (files.enabled) return SceneAssetHandler(productions, scenes, files, provider, calls, jobs, completion, transactions)
        LoggerFactory.getLogger(javaClass).info("저장소가 설정되지 않아 장면 작업을 받지 않습니다")
        return null
    }
}
