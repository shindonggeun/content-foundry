package foundry.domainlayer.conversation.adapter.`in`.kafka

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.application.service.AnswerStreamer
import foundry.domainlayer.conversation.application.service.ResearchHandler
import foundry.domainlayer.discovery.application.service.ResearchSteps
import foundry.domainlayer.job.application.service.SubmitGate
import foundry.domainlayer.prompt.application.port.out.WritingStyleStore
import foundry.domainlayer.search.application.service.SearchTools
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.global.role.AnswersHere
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/** 조사를 실행하는 곳으로 정한 worker 에만 만든다. 다른 worker 는 `TOPIC_RESEARCH` 를 구독하지 않고 그대로 뜬다. */
@Configuration(proxyBeanMethods = false)
@Profile("worker")
@AnswersHere
class ResearchWorkerConfig {
    /**
     * 검색이 꺼져 있으면 등록하지 않는다. 원문을 읽지 못해 받은 주장을 하나도 저장할 수 없다.
     * null 은 `ObjectProvider<JobHandler>` 에서 빠져 구독도 생기지 않는다(WorkerConfig).
     */
    @Bean
    fun researchHandler(
        steps: ResearchSteps, conversations: ConversationStore, limits: TextLimitStore, provider: TextPort,
        streamer: AnswerStreamer, access: ChannelAccess, gate: SubmitGate, settings: ProductionSettingsStore,
        styles: WritingStyleStore, tools: SearchTools?,
    ): ResearchHandler? {
        if (tools != null) return ResearchHandler(steps, conversations, limits, provider, streamer, access, gate, settings, styles)
        LoggerFactory.getLogger(javaClass).info("검색이 꺼져 있어 조사 작업을 받지 않습니다")
        return null
    }
}
