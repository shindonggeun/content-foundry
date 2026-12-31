package foundry.domainlayer.conversation.adapter.out.settings

import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.application.service.AnswerStreamer
import foundry.domainlayer.search.application.service.SearchTools
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.global.role.AnswersHere
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@AnswersHere
class AnswerConfig {
    /** 검색이 꺼져 있으면 [tools] 가 null 이고 도구 없이 답한다. */
    @Bean
    fun answerStreamer(conversations: ConversationStore, limits: TextLimitStore, provider: TextPort, tools: SearchTools?) =
        AnswerStreamer(conversations, limits, provider, tools = tools)
}
