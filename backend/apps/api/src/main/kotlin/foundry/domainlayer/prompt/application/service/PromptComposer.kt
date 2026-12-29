package foundry.domainlayer.prompt.application.service

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.prompt.application.port.out.PromptTemplateStore
import foundry.domainlayer.prompt.application.port.out.WritingStyleStore
import foundry.domainlayer.prompt.domain.model.CHANNEL_VARIABLE_PREFIX
import foundry.domainlayer.prompt.domain.model.ChannelVariable
import foundry.domainlayer.prompt.domain.model.ComposedPrompt
import foundry.domainlayer.prompt.domain.model.PromptInput
import foundry.domainlayer.prompt.domain.model.PromptTemplate
import foundry.domainlayer.prompt.domain.model.PromptText
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import java.util.UUID

/** 채운 글은 메시지가 되므로 메시지 하나의 한도와 같다. */
const val MAX_PROMPT_CHARS = 10_000

/**
 * 템플릿의 변수를 보내는 사람의 값과 채널의 말투, 제작 설정으로 채운다.
 * 거절하는 이유의 이름은 `templateId` 와 `variables/이름` 이고, 글 전체의 이유는 `variables` 다.
 */
@Service
class PromptComposer(
    private val templates: PromptTemplateStore,
    private val styles: WritingStyleStore,
    private val settings: ProductionSettingsStore,
) {
    /**
     * 메시지로 보낼 글을 만든다. 권한은 부르는 쪽이 확인한다.
     * @throws UnprocessableRequestException 쓸 수 없는 템플릿이거나 채울 수 없는 변수가 있다
     * @throws VersionConflictException 채운 글이 미리 본 글과 다르다. 보지 않은 글이 그 사람의 구독으로 나가지 않게 한다
     */
    fun compose(channelId: UUID, input: PromptInput): ComposedPrompt {
        // 다른 채널의 템플릿인지 없는 템플릿인지 구분하지 않는다(ADR-020)
        val template = templates.find(channelId, input.templateId, input.version)
            ?: throw UnprocessableRequestException(mapOf("templateId" to "이 채널의 템플릿이 아닙니다"))
        val prompt = fill(template, input.variables)
        if (input.textHash != null && input.textHash != prompt.textHash) throw VersionConflictException()
        return prompt
    }

    /** [compose] 와 같은 규칙으로 채운다. */
    fun preview(template: PromptTemplate, variables: Map<String, String>): ComposedPrompt =
        fill(template, variables)

    private fun fill(template: PromptTemplate, given: Map<String, String>): ComposedPrompt {
        if (template.summary.archivedAt != null) {
            throw UnprocessableRequestException(mapOf("templateId" to ARCHIVED_TEMPLATE))
        }
        val text = PromptText(template.body)
        val channel = channelValues(template.channelId, text.channelVariables)
        val reasons = buildMap {
            (text.variables - given.keys).forEach { put(it, "값이 필요합니다") }
            channel.filterValues { it == null }.keys.forEach { put(it, "채널 말투를 먼저 정합니다") }
            (given.keys - text.variables.toSet()).forEach {
                put(it, if (it.startsWith(CHANNEL_VARIABLE_PREFIX)) "채널 설정에서 채우는 변수입니다" else "템플릿에 없는 변수입니다")
            }
        }
        if (reasons.isNotEmpty()) throw UnprocessableRequestException(reasons.mapKeys { "variables/${it.key}" })

        val values = given + channel.mapValues { checkNotNull(it.value) }
        if (text.filledLength(values) > MAX_PROMPT_CHARS) {
            throw UnprocessableRequestException(mapOf("variables" to "변수를 채운 글이 ${MAX_PROMPT_CHARS}자를 넘습니다"))
        }
        return ComposedPrompt(template, text.fill(values))
    }

    /** 값을 정하지 않은 변수는 null 이다. */
    private fun channelValues(channelId: UUID, names: List<String>): Map<String, String?> {
        if (names.isEmpty()) return emptyMap()
        val style = styles.findCurrent(channelId)?.values
        val production = checkNotNull(settings.findCurrent(channelId)).values
        return ChannelVariable.entries.filter { it.key in names }.associate { variable ->
            variable.key to when (variable) {
                ChannelVariable.TONE -> style?.tone
                ChannelVariable.AUDIENCE -> style?.audience
                ChannelVariable.AVOID -> style?.avoid?.joinToString("\n") { "- $it" }?.ifEmpty { "없음" }
                ChannelVariable.DURATION -> production.targetDurationSeconds.toString()
                ChannelVariable.SCENE_COUNT -> production.targetSceneCount.toString()
            }
        }
    }
}
