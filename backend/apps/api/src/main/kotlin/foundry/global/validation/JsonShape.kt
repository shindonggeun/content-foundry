package foundry.global.validation

import tools.jackson.core.JsonPointer
import tools.jackson.databind.JsonNode

/** 초안 전체에서 모르는 필드를 이만큼만 알려 준다. 응답이 읽은 글만큼 커지지 않는다. */
private const val MAX_UNKNOWN_FIELDS = 10

/** 응답에 옮기는 이름의 한도. 답변에서 찾은 JSON 은 키의 길이와 글자에 한도가 거의 없다. */
private const val MAX_FIELD_NAME = 100
private val FIELD_NAME = ONE_LINE_TEXT.withoutHiddenText()

/** [value] 는 [problems] 가 비었을 때만 있다. 이름은 읽은 객체 안의 JSON Pointer 이고, 객체 자체면 빈 문자열이다. */
class DraftReading<T>(val value: T?, val problems: Map<String, String>)

/** 모양이 맞는 초안에 업무 규칙의 [problems] 를 붙인다. 이름은 앞의 `/` 를 뺀 JSON Pointer 다. */
internal fun <T> T.readingWith(problems: Map<String, String>): DraftReading<T> =
    DraftReading(takeIf { problems.isEmpty() }, problems.mapKeys { (name, _) -> "/$name" })

/** 답변이나 본문에서 읽은 초안의 모양. 모르는 필드와 빠지거나 종류가 틀린 필드를 모은다. */
internal class ShapeProblems {
    val found = linkedMapOf<String, String>()
    private var unknown = 0

    /** [at] 은 [json] 의 JSON Pointer 다. */
    fun check(json: JsonNode, fields: Map<String, (JsonNode?) -> String?>, at: String) {
        (json.propertyNames() - fields.keys).forEach { name ->
            if (unknown == MAX_UNKNOWN_FIELDS) return@forEach
            val readable = canRepeat(name)
            val path = if (readable) at + JsonPointer.empty().appendProperty(name) else at
            val reason = if (readable) "모르는 필드입니다" else "이름이 길거나 쓸 수 없는 문자가 든 모르는 필드가 있습니다"
            if (found.put(path, reason) == null) unknown++
        }
        fields.forEach { (name, problem) -> problem(json[name])?.let { found["$at/$name"] = it } }
    }

    /** 배열의 항목이 객체면 [check] 하고, 아니면 그 자리를 적는다. */
    fun checkEach(array: JsonNode, fields: Map<String, (JsonNode?) -> String?>, at: String) {
        array.values().forEachIndexed { index, item ->
            if (item.isObject) check(item, fields, "$at/$index") else found["$at/$index"] = "객체여야 합니다"
        }
    }
}

private fun canRepeat(name: String): Boolean =
    name.isEmpty() || (name.codePointCount(0, name.length) <= MAX_FIELD_NAME && FIELD_NAME.matches(name))

internal fun requiredTextProblem(value: JsonNode?): String? =
    if (value == null || value.isNull) "필수입니다" else optionalTextProblem(value)

/** null 은 적지 않은 것과 같다. */
internal fun optionalTextProblem(value: JsonNode?): String? =
    if (value == null || value.isNull || value.isString) null else "문자열이어야 합니다"

/** [sizeProblem] 은 항목 수가 틀린 이유를 답한다. */
internal fun requiredArrayProblem(value: JsonNode?, sizeProblem: (Int) -> String?): String? = when {
    value == null || value.isNull -> "필수입니다"
    !value.isArray -> "배열이어야 합니다"
    else -> sizeProblem(value.size())
}
