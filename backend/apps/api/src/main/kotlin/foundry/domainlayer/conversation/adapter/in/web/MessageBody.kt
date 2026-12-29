package foundry.domainlayer.conversation.adapter.`in`.web

import foundry.domainlayer.conversation.domain.model.MessageInput
import foundry.domainlayer.prompt.adapter.`in`.web.toVariables
import foundry.domainlayer.prompt.adapter.`in`.web.variableProblems
import foundry.domainlayer.prompt.application.service.MAX_PROMPT_CHARS
import foundry.domainlayer.prompt.domain.model.PromptInput
import foundry.global.error.UnprocessableRequestException
import foundry.global.validation.MULTI_LINE_TEXT_WITH_TABS
import foundry.global.web.ErrorDetail
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.readJsonObject
import foundry.global.web.unknownFields
import jakarta.servlet.http.HttpServletRequest
import tools.jackson.databind.JsonNode
import java.util.UUID

private val TEXT = TextField("text", 1..MAX_PROMPT_CHARS, MULTI_LINE_TEXT_WITH_TABS)
private const val TEMPLATE = "template"
private const val VARIABLES = "variables"
private val TEMPLATE_ID = TextField("templateId", 36..36, UUID_TEXT)
private val VERSION = IntegerField("version", 1L..999_999_999)
private val TEXT_HASH = TextField("textHash", 64..64, Regex("[0-9a-f]{64}"), required = false)
private val TEMPLATE_FIELDS = listOf(TEMPLATE_ID, VERSION, TEXT_HASH)

/** [fields] 는 요청 해시에 넣을 값이다. 이름은 앞의 `/` 를 뺀 JSON Pointer 다. */
internal class MessageBody(val input: MessageInput, val fields: Map<String, String>)

/** 본문에는 `text` 와 `template` 중 하나만 있다. */
internal fun HttpServletRequest.readMessage(): MessageBody {
    val root = readJsonObject(::messageProblems)
    val template = root[TEMPLATE]
        ?: return TEXT.text(root[TEXT.name]).let { MessageBody(MessageInput.Text(it), mapOf(TEXT.name to it)) }
    val fields = TEMPLATE_FIELDS.mapNotNull { field ->
        template[field.name]?.takeUnless { it.isNull }?.let { field.name to field.text(it) }
    }.toMap()
    val variables = template[VARIABLES].toVariables()
    val input = PromptInput(
        UUID.fromString(fields.getValue(TEMPLATE_ID.name)),
        fields.getValue(VERSION.name).toInt(),
        variables,
        fields[TEXT_HASH.name],
    )
    return MessageBody(
        MessageInput.Template(input),
        (fields + variables.mapKeys { "$VARIABLES/${it.key}" }).mapKeys { "$TEMPLATE/${it.key}" },
    )
}

/** 템플릿을 채우지 못한 이유의 이름을 본문의 `template` 안으로 옮긴다. */
internal fun UnprocessableRequestException.inTemplate() =
    UnprocessableRequestException(reasons.mapKeys { "$TEMPLATE/${it.key}" })

private fun messageProblems(root: JsonNode): List<ErrorDetail> {
    val template = root[TEMPLATE]
    val problems = when {
        template == null -> listOfNotNull(TEXT.problem(root[TEXT.name])?.let { ErrorDetail("/${TEXT.name}", it) })
        root.has(TEXT.name) -> listOf(ErrorDetail("/$TEMPLATE", "text 와 함께 보내지 않습니다"))
        !template.isObject -> listOf(ErrorDetail("/$TEMPLATE", "객체여야 합니다"))
        else -> template.unknownFields(TEMPLATE_FIELDS.map { it.name }.toSet() + VARIABLES, "/$TEMPLATE") +
            TEMPLATE_FIELDS.mapNotNull { field ->
                field.problem(template[field.name])?.let { ErrorDetail("/$TEMPLATE/${field.name}", it) }
            } + variableProblems(template[VARIABLES], "/$TEMPLATE/$VARIABLES")
    }
    return root.unknownFields(setOf(TEXT.name, TEMPLATE)) + problems
}
