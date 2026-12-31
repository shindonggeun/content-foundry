package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.domain.model.AnswerReason
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.AnswerText
import foundry.domainlayer.conversation.domain.model.KeepAlive
import foundry.domainlayer.conversation.domain.model.Message
import foundry.domainlayer.conversation.domain.model.Turn
import foundry.domainlayer.search.application.service.SearchTools
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.application.port.out.TextStream
import foundry.domainlayer.text.application.service.ToolLoop
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextLimit
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.ToolNotice
import foundry.global.error.kinds
import foundry.global.stream.HEARTBEAT_AFTER
import foundry.global.stream.LongStreams
import foundry.global.stream.StreamConnection
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/** 답변을 받는 클라이언트. 쓰지 못하면 예외를 던진다. */
interface AnswerClient {
    fun accepted(turn: Turn)

    fun delta(text: String)

    /** 답변이 쓰는 도구의 시작이나 끝. */
    fun tool(notice: ToolNotice)

    /** 저장까지 끝난 답변. */
    fun finished(answer: Message)

    /** 오래 쓴 것이 없을 때 중간의 프록시가 끊지 않게 보낸다. */
    fun heartbeat()
}

/** 답변 하나가 쓸 수 있는 도구. */
enum class AnswerTools {
    /** 검색하고, 찾은 주소와 사용자가 적은 주소를 읽는다. */
    ALL,

    /** 검색하고, 그 답변이 찾은 주소만 읽는다. 질문을 서버가 만들었을 때 쓴다. */
    FOUND_PAGES,

    /** 도구도, 공급사의 내장 검색도 주지 않는다. */
    NONE,
}

/**
 * 커밋된 답변 하나를 공급사에서 받아 클라이언트에 보내고 저장한다. 요청 스레드에서 끝까지 돌고 DB 연결은 저장할 때만 잡는다.
 *
 * 공급사는 한 번만 부르고, 어떻게 끝나도 다시 부르지 않는다. 도구를 쓰면 그 결과를 붙인 새 요청만 더 나가고([ToolLoop]),
 * 그때마다 직전에 중지, 종료, 공급사의 멈춤과 부르는 쪽의 `isHeld` 를 다시 확인한다.
 * 끝낸 상태를 저장한 뒤에만 `finished` 를 보낸다.
 */
class AnswerStreamer(
    private val conversations: ConversationStore,
    private val limits: TextLimitStore,
    private val provider: TextPort,
    private val time: TimeSource = TimeSource.Monotonic,
    private val tools: SearchTools? = null,
) : LongStreams {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 서버가 멈추는 중이면 받던 글까지만 저장하고 끝낸다. */
    @Volatile
    override var stopping = false

    /**
     * 응답이 이미 나갔을 수 있어 예외를 던지지 않는다. 검색을 끈 서버에서는 [offered] 와 관계없이 도구를 주지 않는다.
     *
     * 도구를 쓴 뒤의 요청마다 직전에 [isHeld] 를 묻는다. 작업은 여기서 정지와 시작한 사람의 권한을 본다. true 면 그 요청을
     * 보내지 않고 서버 중단으로 끝낸다. 앞 요청의 답은 모두 받았다. 끝난 이유로는 가를 수 없으므로 왜 막았는지는 부르는 쪽이
     * 기억한다.
     */
    fun stream(
        turn: Turn, request: TextRequest, client: AnswerClient, offered: AnswerTools = AnswerTools.ALL,
        isHeld: () -> Boolean = { false },
    ) {
        val answerId = turn.answer.id
        val connection = StreamConnection(client, time)
        val received = Received()
        val ending = try {
            receive(turn, request, received, connection, offered, isHeld)
        } catch (e: Exception) {
            log.error("답변을 받다가 실패했습니다. 답변 {} cause={}", answerId, e.kinds())
            Ending(AnswerState.INTERRUPTED, AnswerReason.RESPONSE_LOST)
        } ?: return
        if (received.usedTools) {
            log.info("도구를 쓴 답변이 끝났습니다. 답변 {} 공급사 요청 {}번 상태 {}", answerId, received.requests, ending.state)
        }
        val finished = finish(answerId, ending, received.text.value) ?: return
        connection.send { finished(finished) }
    }

    private fun receive(
        turn: Turn, request: TextRequest, received: Received, connection: StreamConnection<AnswerClient>, offered: AnswerTools,
        isHeld: () -> Boolean,
    ): Ending? {
        val committedAt = time.markNow()
        if (!connection.send { accepted(turn) }) return Ending(AnswerState.FAILED, AnswerReason.NOT_SENT)
        if (stopping) return SERVER_STOPPED
        return open(turn.answer.id, request, offered).use {
            relay(turn.answer.id, it, received, connection, committedAt, isHeld)
        }
    }

    private fun open(answerId: UUID, request: TextRequest, offered: AnswerTools): TextStream =
        if (tools == null || offered == AnswerTools.NONE) provider.start(request)
        else ToolLoop(provider, tools.offer(request), tools.session(answerId, request, writtenUrls = offered == AnswerTools.ALL))

    /** 먼저 본 조건 하나로 끝낸다. 저장할 답변이 없어졌으면 null. */
    private fun relay(
        answerId: UUID,
        stream: TextStream,
        received: Received,
        connection: StreamConnection<AnswerClient>,
        committedAt: TimeMark,
        isHeld: () -> Boolean,
    ): Ending? {
        val text = received.text
        val startedAt = time.markNow()
        var heardAt = startedAt
        var savedAt = committedAt
        var saved = ""
        var next: TextEvent.NextRound? = null
        fun remaining() = minOf(MAX_SILENCE - heardAt.elapsedNow(), MAX_TOTAL - startedAt.elapsedNow())
        while (true) {
            if (stopping) return SERVER_STOPPED
            if (next != null || savedAt.elapsedNow() >= SAVE_EVERY) {
                // 받은 글이 없어도 한다. 토큰이나 첫 글자를 기다리는 답변을 다른 요청이 죽은 것으로 보지 않게 한다.
                // 클라이언트에 한 번 쓸 때마다 여기로 돌아와, 느린 쓰기 둘이 저장 없이 이어지지 않는다
                val value = text.value
                val alive = keepAlive(answerId, value.takeIf { it != saved })
                when (alive) {
                    KeepAlive.KEPT -> saved = value
                    KeepAlive.STOP_REQUESTED -> return Ending(AnswerState.STOPPED)
                    KeepAlive.ENDED -> return null
                    null -> Unit
                }
                if (next != null && alive != null) {
                    // 다른 답변이 한도에 닿아 공급사를 멈췄을 수 있다
                    val limited = checked(answerId) { limits.remainingPause(provider.provider) != null }
                    if (limited == true) return failed(text, TextFailure.LIMIT_REACHED)
                    val held = checked(answerId, isHeld)
                    // DB 를 기다리는 동안 종료가 시작됐을 수 있다
                    if (stopping || held == true) return SERVER_STOPPED
                    // 하나라도 확인하지 못했으면 보내지 않고 다음 주기에 다시 본다
                    if (limited == false && held == false) {
                        if (remaining() <= Duration.ZERO) return LOST
                        text.nextRound()
                        received.requests++
                        next.start()
                        next = null
                        heardAt = time.markNow()
                    }
                }
                savedAt = time.markNow()
            }
            val timeLeft = remaining()
            if (timeLeft <= Duration.ZERO) return LOST
            val wait = minOf(SAVE_EVERY - savedAt.elapsedNow(), timeLeft).coerceAtLeast(Duration.ZERO)
            when (val event = stream.next(wait.toJavaDuration())) {
                null -> Unit
                is TextEvent.Progress -> heardAt = time.markNow()
                is TextEvent.Delta -> {
                    heardAt = time.markNow()
                    val added = text.append(event.text)
                    if (added.isNotEmpty() && !connection.send { delta(added) }) return DISCONNECTED
                    if (text.overflowed) return Ending(AnswerState.INTERRUPTED, AnswerReason.TOO_LONG)
                }
                is TextEvent.NextRound -> {
                    heardAt = time.markNow()
                    next = event
                }
                is TextEvent.Tool -> {
                    heardAt = time.markNow()
                    received.usedTools = true
                    if (!connection.send { tool(event.notice) }) return DISCONNECTED
                }
                is TextEvent.Completed ->
                    return if (text.answered) Ending(AnswerState.COMPLETED) else failed(text, TextFailure.PROVIDER_ERROR)
                is TextEvent.Failed -> {
                    event.limit?.let(::pause)
                    return failed(text, event.reason)
                }
                // 도구를 주지 않았는데 불렀다
                is TextEvent.WebSearch, is TextEvent.ToolCalls -> return failed(text, TextFailure.PROVIDER_ERROR)
                is TextEvent.Lost -> return LOST
            }
            if (remaining() <= Duration.ZERO) return LOST
            if (connection.idle >= HEARTBEAT_AFTER && !connection.send { heartbeat() }) return DISCONNECTED
        }
    }

    private fun failed(text: AnswerText, reason: TextFailure) =
        Ending(if (text.value.isEmpty()) AnswerState.FAILED else AnswerState.INTERRUPTED, AnswerReason.of(reason))

    /** DB 가 잠시 답하지 않으면 null. 생존 표시가 만료되기 전에 여러 번 더 시도한다. */
    private fun keepAlive(answerId: UUID, text: String?): KeepAlive? = try {
        conversations.keepAlive(answerId, text)
    } catch (e: RuntimeException) {
        log.warn("받는 중인 답변을 저장하지 못했습니다. 계속 받습니다. 답변 {} cause={}", answerId, e.kinds())
        null
    }

    /** 다음 요청을 막는 [condition]. DB 가 답하지 않으면 null. */
    private fun checked(answerId: UUID, condition: () -> Boolean): Boolean? = try {
        condition()
    } catch (e: RuntimeException) {
        log.warn("다음 요청을 보내도 되는지 읽지 못했습니다. 답변 {} 공급사 {} cause={}", answerId, provider.provider, e.kinds())
        null
    }

    /** 답변을 끝내지 못하더라도 멈춤은 남긴다. 적지 못하면 다음 메시지가 한 번 더 부르고 다시 적는다. */
    private fun pause(limit: TextLimit) = try {
        limits.pause(provider.provider, limit.kind, limit.pause)
    } catch (e: RuntimeException) {
        log.warn("공급사 {} 의 멈춤을 저장하지 못했습니다 cause={}", provider.provider, e.kinds())
    }

    /** 끝내 저장하지 못하면 생존 표시가 만료된 뒤 다른 요청이 서버 중단으로 끝낸다. */
    private fun finish(answerId: UUID, ending: Ending, text: String): Message? {
        repeat(FINISH_ATTEMPTS) { attempt ->
            if (attempt > 0) Thread.sleep(FINISH_RETRY_DELAY.inWholeMilliseconds)
            try {
                return conversations.finish(answerId, ending.state, ending.reason, text)
            } catch (e: RuntimeException) {
                log.warn("답변을 끝내지 못했습니다. 답변 {} cause={}", answerId, e.kinds())
            }
        }
        return null
    }

    private class Ending(val state: AnswerState, val reason: AnswerReason? = null)

    /** 답변 하나를 받으며 쌓인 것. [requests] 는 공급사를 부른 횟수다. */
    private class Received {
        val text = AnswerText()
        var requests = 1
        var usedTools = false
    }

    private companion object {
        /** 저장, 생존 표시, 중지 확인의 간격. 갑자기 죽으면 이만큼의 글을 잃는다. */
        val SAVE_EVERY = 2.seconds

        val MAX_SILENCE = 5.minutes
        val MAX_TOTAL = 15.minutes
        const val FINISH_ATTEMPTS = 3
        val FINISH_RETRY_DELAY = 300.milliseconds

        val DISCONNECTED = Ending(AnswerState.INTERRUPTED, AnswerReason.CLIENT_DISCONNECTED)
        val LOST = Ending(AnswerState.INTERRUPTED, AnswerReason.RESPONSE_LOST)
        val SERVER_STOPPED = Ending(AnswerState.INTERRUPTED, AnswerReason.SERVER_STOPPED)
    }
}
