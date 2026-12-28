package foundry.adapter.text

import foundry.application.connection.requireNoTransaction
import foundry.application.text.TextEvent
import foundry.application.text.TextPort
import foundry.application.text.TextProvider
import foundry.application.text.TextRequest
import foundry.application.text.TextStream
import java.time.Duration

/**
 * 외부 호출 없이 [script] 가 정한 사건을 차례로 내는 공급사. 같은 요청에는 항상 같은 답을 낸다.
 * [pace] 는 사건 사이의 간격이다. 화면에서 글이 흘러나오는 것을 볼 수 있게 한다.
 */
class FakeText(
    private val pace: Duration = Duration.ofMillis(40),
    private val script: (TextRequest) -> List<TextEvent> = ::reply,
) : TextPort {
    override val provider = TextProvider.FAKE
    override val model = "fake-text-1"

    override fun start(request: TextRequest): TextStream {
        requireNoTransaction()
        val events = ArrayDeque(script(request))
        return object : TextStream {
            /** [script] 에 끝 사건이 없으면 끝까지 침묵한다. */
            override fun next(wait: Duration): TextEvent? {
                Thread.sleep(if (events.isEmpty()) wait else minOf(pace, wait))
                return events.removeFirstOrNull()
            }

            override fun close() = events.clear()
        }
    }
}

private const val CHUNK_CHARS = 8

/** 실제 답변으로 착각하지 않게 가짜라고 적는다. */
private fun reply(request: TextRequest): List<TextEvent> {
    val question = request.messages.last().text
    val characters = question.codePointCount(0, question.length)
    val text = "가짜 공급사의 답변입니다. GPT 를 부르지 않았습니다.\n\n" +
        "- 이번 메시지: ${characters}자\n- 함께 보낸 앞 메시지: ${request.messages.size - 1}개"
    return text.chunked(CHUNK_CHARS).map(TextEvent::Delta) + TextEvent.Completed
}
