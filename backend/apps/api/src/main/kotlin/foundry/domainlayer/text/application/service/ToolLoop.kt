package foundry.domainlayer.text.application.service

import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.application.port.out.TextStream
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.ToolCall
import foundry.domainlayer.text.domain.model.ToolNotice
import foundry.domainlayer.text.domain.model.ToolResult
import foundry.domainlayer.text.domain.model.ToolTurn
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.NANOSECONDS

/** 답변 하나가 쓰는 도구. 호출을 하나씩 차례로 받는다. */
interface ToolSession {
    /** 저장하지 못하면 null. 저장을 마쳐야 이어지는 함수가 그 주소를 읽을 수 있다. */
    fun record(search: TextEvent.WebSearch): ToolNotice? = null

    /**
     * 실패도 결과로 돌려주고 예외를 던지지 않는다. 부르는 스레드가 interrupt 되면 그 표시를 남긴 채 돌아온다.
     * [notify] 에는 시작과 끝을 알린다.
     */
    fun run(call: ToolCall, notify: (ToolNotice) -> Unit): ToolResult
}

/**
 * 모델이 도구를 부르면 [session] 에서 돌리고, 결과를 붙인 새 요청으로 이어 받아 답변 하나로 낸다(ADR-055).
 *
 * 다음 요청은 앞 응답이 [TextEvent.ToolCalls] 로 온전히 끝났을 때만, [TextEvent.NextRound] 를 받은 쪽이 시작해야 나간다.
 * 실패했거나 결과를 모르면 그대로 끝나므로 같은 요청이 두 번 나가지 않는다.
 */
class ToolLoop(
    private val provider: TextPort,
    private var request: TextRequest,
    private val session: ToolSession,
) : TextStream {
    /** 도구를 돌리는 동안과 다음 왕복을 시작하기 전에는 null. */
    private var current: TextStream? = provider.start(request)
    private var rounds = 1
    private var searchesLeft = request.webSearchLimit

    /** 도구 스레드가 넣고 [next] 를 부르는 스레드가 돌린다. */
    private val steps = LinkedBlockingQueue<() -> TextEvent>()
    private var tools: Thread? = null

    private var written = false

    /** 다음 글 앞에 빈 줄을 넣는다. 도구를 쓰기 전과 뒤의 글이 한 문장처럼 붙지 않게 한다. */
    private var separate = false

    override fun next(wait: Duration): TextEvent? {
        val stream = current ?: return steps.poll(wait.toNanos(), NANOSECONDS)?.invoke()
        return when (val event = stream.next(wait)) {
            is TextEvent.Delta -> joined(event)
            is TextEvent.WebSearch -> {
                if (event.calls !in 1..searchesLeft) return TextEvent.Failed(TextFailure.TOOL_LIMIT)
                searchesLeft -= event.calls
                TextEvent.Tool(session.record(event) ?: return TextEvent.Failed(TextFailure.PROVIDER_ERROR))
            }
            is TextEvent.ToolCalls -> if (rounds < MAX_ROUNDS) runTools(event) else TextEvent.Failed(TextFailure.TOOL_LIMIT)
            else -> event
        }
    }

    override fun close() {
        current?.close()
        tools?.interrupt()
    }

    private fun joined(delta: TextEvent.Delta): TextEvent {
        if (delta.text.isEmpty()) return delta
        written = true
        if (!separate) return delta
        separate = false
        return TextEvent.Delta("\n\n${delta.text}")
    }

    private fun runTools(round: TextEvent.ToolCalls): TextEvent {
        current?.close()
        current = null
        tools = Thread.ofVirtual().name("answer-tools").start {
            val results = runCatching {
                round.calls.asSequence().takeWhile { !Thread.currentThread().isInterrupted }
                    .map { call -> session.run(call) { notice -> steps.add { TextEvent.Tool(notice) } } }
                    .toList()
            }
            steps.add { nextRound(ToolTurn(round.carry, results.getOrThrow())) }
        }
        return TextEvent.Progress
    }

    /** 마지막 왕복에는 도구를 주지 않는다. 한도를 다 쓴 모델이 도구를 또 불러 모은 자료까지 버리지 않게 한다. */
    private fun nextRound(turn: ToolTurn) = TextEvent.NextRound {
        rounds++
        val offered = if (rounds < MAX_ROUNDS) request.tools else emptyList()
        request = request.run {
            TextRequest(requestedBy, purpose, instructions, messages, offered, turns + turn, if (offered.isEmpty()) 0 else searchesLeft)
        }
        current = provider.start(request)
        separate = written
    }

    private companion object {
        /** 검색 3번, 읽기 4번, 마지막 답 하나. */
        const val MAX_ROUNDS = 8
    }
}
