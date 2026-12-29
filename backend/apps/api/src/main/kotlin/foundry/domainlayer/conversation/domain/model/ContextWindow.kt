package foundry.domainlayer.conversation.domain.model

import foundry.domainlayer.text.domain.model.TextMessage
import foundry.domainlayer.text.domain.model.TextRole

/** 짝수여야 한다. 질문과 답변이 갈리지 않는다. */
const val MAX_CONTEXT_MESSAGES = 40

private const val MAX_CONTEXT_CHARS = 40_000

/**
 * 공급사에 보낼 메시지. [text] 를 넣고 [recent] 의 최근 턴부터 거꾸로 붙이다가 글자 수를 넘는 턴에서 멈춘다.
 * 답변 글이 없는 턴은 건너뛴다. [recent] 는 최근 것부터 [MAX_CONTEXT_MESSAGES] 개까지다.
 */
internal fun contextWindow(recent: List<Message>, text: String): List<TextMessage> {
    var room = MAX_CONTEXT_CHARS - text.characters
    val kept = ArrayDeque(listOf(TextMessage(TextRole.USER, text)))
    for ((answer, question) in recent.chunked(2)) {
        if (answer.text.isEmpty()) continue
        room -= answer.text.characters + question.text.characters
        if (room < 0) break
        kept.addFirst(TextMessage(TextRole.ASSISTANT, answer.text))
        kept.addFirst(TextMessage(TextRole.USER, question.text))
    }
    return kept
}

/** 코드 포인트 수. DB 와 openapi 의 길이도 이렇게 센다. */
private val String.characters get() = codePointCount(0, length)
