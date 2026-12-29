package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.content.application.service.DraftReading
import foundry.domainlayer.content.application.service.readRevisionDraft
import foundry.domainlayer.content.application.service.readSceneDraft
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.global.error.UnprocessableRequestException
import tools.jackson.databind.JsonNode

/** 이유의 이름이 `answer` 면 [answer] 에서 객체를 찾지 못한 것이고, `answer/scenes/0/caption` 처럼 이어지면 찾은 객체 안의 위치다. */
internal fun draftIn(answer: String): RevisionDraft = readRevisionDraft(jsonObjectIn(answer)).inAnswer()

/** 장면 하나짜리 답변. 나머지는 [draftIn] 과 같다. */
internal fun sceneIn(answer: String): SceneDraft = readSceneDraft(jsonObjectIn(answer)).inAnswer()

internal fun jsonObjectIn(answer: String): JsonNode = when (val search = findJsonObject(answer)) {
    is JsonSearch.Found -> search.json
    is JsonSearch.Missing -> throw UnprocessableRequestException(mapOf("answer" to search.reason))
}

private fun <T : Any> DraftReading<T>.inAnswer(): T =
    value ?: throw UnprocessableRequestException(problems.mapKeys { (path, _) -> "answer$path" })
