package foundry.domainlayer.prompt.adapter.`in`.web

import foundry.domainlayer.prompt.domain.model.MAX_VARIABLES
import foundry.domainlayer.prompt.domain.model.VARIABLE_NAME
import foundry.global.validation.MULTI_LINE_TEXT_WITH_TABS
import foundry.global.web.ErrorDetail
import foundry.global.web.TextField
import tools.jackson.databind.JsonNode

private val VALUE = TextField("value", 1..5000, MULTI_LINE_TEXT_WITH_TABS)

/** 변수 이름과 값을 담은 객체의 틀린 곳. [at] 은 그 객체의 JSON Pointer 다. */
internal fun variableProblems(value: JsonNode?, at: String): List<ErrorDetail> {
    val problem = when {
        value == null || value.isNull -> "필수입니다"
        !value.isObject -> "객체여야 합니다"
        value.size() > MAX_VARIABLES -> "${MAX_VARIABLES}개까지입니다"
        !value.propertyNames().all(VARIABLE_NAME::matches) -> "이름은 한글, 영문자, 숫자, 밑줄로 1~30자여야 합니다"
        else -> return value.properties().mapNotNull { (name, text) ->
            VALUE.problem(text)?.let { ErrorDetail("$at/$name", it) }
        }
    }
    return listOf(ErrorDetail(at, problem))
}

/** [variableProblems] 를 통과한 객체만 넘긴다. */
internal fun JsonNode.toVariables(): Map<String, String> =
    properties().associate { (name, text) -> name to text.stringValue() }
