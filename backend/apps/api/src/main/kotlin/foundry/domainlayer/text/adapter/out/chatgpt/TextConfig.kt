package foundry.domainlayer.text.adapter.out.chatgpt

import foundry.domainlayer.connection.adapter.out.chatgpt.Endpoints
import foundry.domainlayer.connection.application.service.ChatGptAccess
import foundry.domainlayer.text.adapter.out.fake.FakeText
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.domain.model.TextProvider
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/** 모르는 공급사면 기동하지 않는다. */
@ConfigurationProperties("foundry.text")
class TextSettings(
    val provider: TextProvider,
    val chatgptModel: String,
    val chatgptReasoningMode: String = "",
    val chatgptReasoningEffort: String = "",
) {
    init {
        // 다른 자리의 값을 잘못 적었을 수 있어 문장에 넣지 않는다
        require(provider != TextProvider.CHATGPT || MODEL_NAME.matches(chatgptModel)) {
            "TEXT_PROVIDER 가 chatgpt 면 CHATGPT_MODEL 에 모델 이름이 필요합니다"
        }
    }

    internal fun reasoning() = buildMap {
        if (chatgptReasoningMode.isNotBlank()) {
            require(chatgptReasoningMode == "pro") { "CHATGPT_REASONING_MODE 는 비워 두거나 pro 여야 합니다" }
            put("mode", chatgptReasoningMode)
        }
        if (chatgptReasoningEffort.isNotBlank()) {
            require(chatgptReasoningEffort in EFFORTS) {
                "CHATGPT_REASONING_EFFORT 는 비워 두거나 low, medium, high, xhigh, max 중 하나여야 합니다"
            }
            put("effort", chatgptReasoningEffort)
        }
    }

    private companion object {
        val EFFORTS = setOf("low", "medium", "high", "xhigh", "max")

        /** `conversation_messages_answer` 와 같다. */
        val MODEL_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")
    }
}

/** 공급사는 설정으로만 바뀐다. 실패나 한도에 다른 공급사로 넘어가는 코드는 두지 않는다. */
@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(TextSettings::class)
class TextConfig {
    @Bean
    fun textPort(settings: TextSettings, endpoints: Endpoints, access: ChatGptAccess): TextPort {
        val reasoning = settings.reasoning()
        return when (settings.provider) {
            TextProvider.FAKE -> FakeText()
            TextProvider.CHATGPT -> ChatGptText(endpoints, access, settings.chatgptModel, reasoning = reasoning)
        }
    }
}
