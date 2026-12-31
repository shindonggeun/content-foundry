package foundry.domainlayer.render.adapter.`in`.kafka

import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.audio.application.service.SoundPlanService
import foundry.domainlayer.content.application.service.RenderingContent
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.notification.application.service.NotificationRequests
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.render.adapter.out.remotion.RemotionEngine
import foundry.domainlayer.render.adapter.out.remotion.RemotionSettings
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.application.port.out.RenderStore
import foundry.domainlayer.render.application.service.FinalRenderHandler
import foundry.domainlayer.render.application.service.ProductionTimelines
import foundry.domainlayer.render.application.service.VideoRenders
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.transaction.support.TransactionOperations
import java.nio.file.Path

/** 나머지 한도는 [RemotionSettings] 의 기본값을 쓴다. [workerDir] 이 비어 있으면 이 프로세스는 합성을 받지 않는다. */
@ConfigurationProperties("foundry.render")
class RenderWorkerSettings(val workerDir: String, val workRoot: String, val browserExecutable: String) {
    fun toRemotion() = RemotionSettings(
        workerDir = Path.of(workerDir), workRoot = Path.of(workRoot),
        browserExecutable = browserExecutable.takeIf { it.isNotBlank() }?.let(Path::of),
    )
}

@Configuration(proxyBeanMethods = false)
@Profile("worker")
@EnableConfigurationProperties(RenderWorkerSettings::class)
class RenderWorkerConfig {
    /**
     * 실행기나 저장소가 없는 worker 는 등록하지 않는다. 구독하면 명령을 받아 모두 실패로 끝낸다.
     * null 은 `ObjectProvider<JobHandler>` 에서 빠져 구독도 생기지 않는다(WorkerConfig).
     */
    @Bean
    fun finalRenderHandler(
        settings: RenderWorkerSettings, storage: ObjectStorage, files: GeneratedAssets, inputs: RenderInputReader,
        productions: Productions, timelines: ProductionTimelines, renders: RenderStore, contents: RenderingContent,
        jobs: JobStore, completion: JobCompletion, transactions: TransactionOperations, sounds: SoundPlanService,
        notifications: NotificationRequests,
    ): FinalRenderHandler? {
        if (settings.workerDir.isBlank() || !storage.enabled) {
            LoggerFactory.getLogger(javaClass).info("렌더 실행기나 저장소가 설정되지 않아 완성본 합성을 받지 않습니다")
            return null
        }
        val videos = VideoRenders(inputs, RemotionEngine(settings.toRemotion()), storage, files)
        return FinalRenderHandler(productions, timelines, sounds, videos, renders, contents, jobs, completion, notifications, transactions)
    }
}
