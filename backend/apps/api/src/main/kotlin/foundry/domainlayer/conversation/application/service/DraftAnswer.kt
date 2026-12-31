package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.content.application.service.readRevisionDraft
import foundry.domainlayer.content.application.service.readSceneDraft
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Message
import foundry.domainlayer.discovery.application.service.readResearchDraft
import foundry.domainlayer.discovery.application.service.readResearchShape
import foundry.domainlayer.discovery.domain.model.ResearchDraft
import foundry.global.error.UnprocessableRequestException
import foundry.global.validation.DraftReading
import tools.jackson.databind.JsonNode
import java.util.UUID

/** 이유의 이름이 `answer` 면 [answer] 에서 객체를 찾지 못한 것이고, `answer/scenes/0/caption` 처럼 이어지면 찾은 객체 안의 위치다. */
internal fun draftIn(answer: String): RevisionDraft = readRevisionDraft(jsonObjectIn(answer)).inAnswer()

/** 장면 하나짜리 답변. 나머지는 [draftIn] 과 같다. */
internal fun sceneIn(answer: String): SceneDraft = readSceneDraft(jsonObjectIn(answer)).inAnswer()

/** 조사 회차로 저장할 주장. 나머지는 [draftIn] 과 같다. 원문을 읽었는지와 인용이 맞는지는 저장할 때 본다. */
internal fun researchDraftIn(answer: String): ResearchDraft = readResearchDraft(jsonObjectIn(answer)).inAnswer()

/** [researchDraftIn] 과 같고, 글자나 길이가 틀린 주장도 읽는다. 조사 작업이 그 문제를 모아 다시 쓰게 한다. */
internal fun researchClaimsIn(answer: String): ResearchDraft = readResearchShape(jsonObjectIn(answer)).inAnswer()

/** 사람이 고른 끝난 답변. 끊긴 답변도 받은 글을 돌려준다. 그 안의 초안이 온전한지는 읽어 봐야 안다. */
internal fun ConversationStore.finishedAnswer(conversationId: UUID, answerId: UUID): Message {
    val message = findMessage(conversationId, answerId)
    val answer = message?.answer ?: throw UnprocessableRequestException(mapOf("messageId" to "이 대화의 답변이 아닙니다"))
    if (answer.state == AnswerState.STREAMING) throw AnswerInProgressException("고른 답변을 아직 받는 중입니다")
    return message
}

internal fun jsonObjectIn(answer: String): JsonNode = when (val search = findJsonObject(answer)) {
    is JsonSearch.Found -> search.json
    is JsonSearch.Missing -> throw UnprocessableRequestException(mapOf("answer" to search.reason))
}

private fun <T : Any> DraftReading<T>.inAnswer(): T =
    value ?: throw UnprocessableRequestException(problems.mapKeys { (path, _) -> "answer$path" })
