package foundry.application.prompt

import foundry.application.UnprocessableRequestException
import foundry.application.VersionConflictException
import foundry.application.channel.ProductionSettingsStore
import foundry.application.stableHash
import org.springframework.stereotype.Service
import java.util.UUID

/** 메시지 하나의 한도와 같다. */
private const val MAX_TEXT_CHARS = 10_000

/** 보내는 사람이 고른 버전과 채운 값. [textHash] 는 미리 본 글의 것이고, 없으면 비교하지 않는다. */
class PromptInput(
    val templateId: UUID,
    val version: Int,
    val variables: Map<String, String>,
    val textHash: String?,
)

/** 변수를 모두 채운 글. */
class ComposedPrompt(val template: PromptTemplate, val text: String) {
    /** 채운 글의 해시. 규칙을 바꾸면 접두어를 올린다. */
    val textHash: String = stableHash("prompt-v1", text)
}

/** 템플릿의 변수를 보내는 사람의 값과 채널의 말투, 제작 설정으로 채운다. */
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
            ?: throw UnprocessableRequestException(mapOf("template/templateId" to "이 채널의 템플릿이 아닙니다"))
        val prompt = fill(template, input.variables, "template/", whole = "template")
        if (input.textHash != null && input.textHash != prompt.textHash) throw VersionConflictException()
        return prompt
    }

    /** 요청 본문이 변수뿐인 미리보기. [compose] 와 같은 규칙으로 채운다. */
    fun preview(template: PromptTemplate, variables: Map<String, String>): ComposedPrompt =
        fill(template, variables, at = "", whole = "variables")

    /** 이유의 이름은 [at] 을 붙인 요청 필드다. 글 전체의 이유는 [whole] 에 적는다. */
    private fun fill(template: PromptTemplate, given: Map<String, String>, at: String, whole: String): ComposedPrompt {
        if (template.summary.archivedAt != null) {
            throw UnprocessableRequestException(mapOf("${at}templateId" to ARCHIVED_TEMPLATE))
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
        if (reasons.isNotEmpty()) throw UnprocessableRequestException(reasons.mapKeys { "${at}variables/${it.key}" })

        val filled = text.fill(given + channel.mapValues { checkNotNull(it.value) })
        if (filled.codePointCount(0, filled.length) > MAX_TEXT_CHARS) {
            throw UnprocessableRequestException(mapOf(whole to "변수를 채운 글이 ${MAX_TEXT_CHARS}자를 넘습니다"))
        }
        return ComposedPrompt(template, filled)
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
