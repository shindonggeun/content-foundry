package foundry.domainlayer.text.adapter.out.fake

import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.application.port.out.TextStream
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.ToolCall
import foundry.domainlayer.text.domain.model.WebToolNames
import foundry.global.transaction.requireNoTransaction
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

private const val SEARCH_MARK = "검색:"
private const val READ_MARK = "읽기:"

/**
 * 실제 답변으로 착각하지 않게 가짜라고 적는다.
 * 메시지가 `검색: 검색어` 면 검색하고 첫 결과를 읽은 뒤, `읽기: 주소` 면 읽은 뒤 답한다.
 */
private fun reply(request: TextRequest): List<TextEvent> {
    nextCall(request)?.let { return listOf(TextEvent.ToolCalls(listOf(it), carry = null)) }
    val question = request.messages.last().text
    val characters = question.codePointCount(0, question.length)
    val text = "가짜 공급사의 답변입니다. GPT 를 부르지 않았습니다.\n\n" +
        "- 이번 메시지: ${characters}자\n- 함께 보낸 앞 메시지: ${request.messages.size - 1}개" +
        request.turns.flatMap { it.results }.joinToString("") { "\n- ${summary(it.output)}" }
    return text.chunked(CHUNK_CHARS).map(TextEvent::Delta) + TextEvent.Completed
}

private fun nextCall(request: TextRequest): ToolCall? {
    if (request.tools.isEmpty()) return null
    val question = request.messages.last().text.lineSequence().first()
    val turns = request.turns.size
    return when {
        question.startsWith(SEARCH_MARK) && turns == 0 -> call(
            turns, WebToolNames.SEARCH_WEB, WebToolNames.QUERY, question.removePrefix(SEARCH_MARK),
        )
        question.startsWith(SEARCH_MARK) && turns == 1 ->
            firstUrl(request)?.let { call(turns, WebToolNames.READ_PAGE, WebToolNames.URL, it) }
        question.startsWith(READ_MARK) && turns == 0 -> call(
            turns, WebToolNames.READ_PAGE, WebToolNames.URL, question.removePrefix(READ_MARK),
        )
        else -> null
    }
}

private fun call(turn: Int, tool: String, argument: String, value: String) =
    ToolCall("fake-call-${turn + 1}", tool, mapOf(argument to value.trim()))

private fun firstUrl(request: TextRequest): String? {
    val results = request.turns.last().results.single().output[WebToolNames.RESULTS] as? List<*>
    return (results?.firstOrNull() as? Map<*, *>)?.get(WebToolNames.URL) as? String
}

private fun summary(output: Map<String, Any?>): String {
    val results = output[WebToolNames.RESULTS] as? List<*>
    return when {
        results != null -> "검색 결과: ${results.size}개"
        WebToolNames.TEXT in output -> "읽은 글: ${output[WebToolNames.TEXT].toString().length}자"
        else -> "도구 실패: ${output[WebToolNames.ERROR]}"
    }
}
