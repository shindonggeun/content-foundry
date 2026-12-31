package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.domainlayer.conversation.domain.model.AnswerReason
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.KeepAlive
import foundry.domainlayer.conversation.domain.model.Question
import foundry.domainlayer.search.application.port.out.PagePort
import foundry.domainlayer.search.application.port.out.SearchPort
import foundry.domainlayer.search.application.service.SearchTools
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.application.port.out.TextStream
import foundry.domainlayer.text.domain.model.LimitKind
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextLimit
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.ToolCall
import foundry.global.role.StreamShutdown
import foundry.support.MemoryConversationStore
import foundry.support.MemorySearchLog
import foundry.support.RecordingAnswerClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.toKotlinDuration

/** 답변 하나가 끝나는 모든 길과 저장, 생존 표시, heartbeat 의 간격. 시계는 테스트가 돌린다. */
@ExtendWith(OutputCaptureExtension::class)
class AnswerStreamerTest {
    private val time = TestTimeSource()
    private val store = MemoryConversationStore()
    private val conversation = store.add()
    private val limits = RecordingLimits()
    private val client = RecordingAnswerClient()

    private var starts = 0
    private var closed = false

    @Test
    fun `completed answer is saved before it is announced`() {
        store.beforeFinish = { assertFalse(client.events.any { it.startsWith("finished") }) }
        run(text("안녕"), text("하세요"), event(TextEvent.Completed))
        assertEnded(AnswerState.COMPLETED, null, "안녕하세요")
        assertEquals(listOf("accepted STREAMING", "delta 안녕", "delta 하세요", "finished COMPLETED"), client.events)
        assertEquals(1, starts)
    }

    @Test
    fun `completion without text is a provider error`() {
        run(text(" \n"), event(TextEvent.Completed))
        assertEnded(AnswerState.FAILED, AnswerReason.PROVIDER_ERROR, "")
    }

    @ParameterizedTest
    @EnumSource(TextFailure::class)
    fun `failure keeps its reason and the state depends on the received text`(failure: TextFailure) {
        run(event(TextEvent.Failed(failure)))
        assertEnded(AnswerState.FAILED, AnswerReason.valueOf(failure.name), "")

        run(text("부분"), event(TextEvent.Failed(failure)))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.valueOf(failure.name), "부분")
        assertEquals(emptyList<String>(), limits.pauses)
    }

    @Test
    fun `lost response is interrupted with or without text`() {
        run(event(TextEvent.Lost))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.RESPONSE_LOST, "")
        run(text("부분"), event(TextEvent.Lost))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.RESPONSE_LOST, "부분")
    }

    @Test
    fun `five minutes of silence is a lost response`() {
        run(text("부분"))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.RESPONSE_LOST, "부분")
        assertEquals(5.minutes, elapsed)
    }

    /** 첫 글자까지 오래 생각하는 모델을 끊지 않는다. */
    @Test
    fun `provider that reports progress is not silent`() {
        run(silence(290), event(TextEvent.Progress), silence(290), text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.COMPLETED, null, "답")
        assertEquals(580.seconds, elapsed)
    }

    @Test
    fun `an answer never takes more than fifteen minutes`() {
        run(*Array(100) { { time += 60.seconds; TextEvent.Delta("$it ") } })
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.RESPONSE_LOST, (0..14).joinToString("") { "$it " })
        assertEquals(15.minutes, elapsed)
    }

    @Test
    fun `text over the limit is cut and the call is closed`() {
        run(text("가".repeat(99_999)), text("나다"))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.TOO_LONG, "가".repeat(99_999) + "나")
        assertEquals("delta 나", client.events[2])
    }

    @Test
    fun `stop is noticed at the next save even without text`() {
        store.onKeepAlive = { KeepAlive.STOP_REQUESTED }
        run()
        assertEnded(AnswerState.STOPPED, null, "")
        assertEquals(2.seconds, elapsed)
        assertEquals("finished STOPPED", client.events.last())
    }

    @Test
    fun `completion that arrives before the stop is seen wins`() {
        store.onKeepAlive = { KeepAlive.STOP_REQUESTED }
        run(text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.COMPLETED, null, "답")
    }

    @Test
    fun `text and the sign of life are saved every two seconds`() {
        run(text("가"), text("나"), silence(5), text("다"), silence(2), event(TextEvent.Completed))
        // 마지막 글은 끝내면서 저장한다
        assertEquals(listOf("가나", null, "가나다"), store.kept)
        assertEnded(AnswerState.COMPLETED, null, "가나다")
    }

    /** 토큰이나 첫 글자를 기다리는 동안에도 살아 있다고 적고, 프록시가 끊지 않게 보낸다. */
    @Test
    fun `waiting for the first text sends heartbeats and signs of life`() {
        run(silence(240), text("답"), event(TextEvent.Completed))
        assertEquals(120, store.kept.size)
        assertEquals(24, client.events.count { it == "heartbeat" })
        assertEnded(AnswerState.COMPLETED, null, "답")
    }

    @Test
    fun `text postpones the heartbeat`() {
        run(*Array(20) { if (it % 2 == 0) silence(8) else text("가") }, event(TextEvent.Completed))
        assertEquals(0, client.events.count { it == "heartbeat" })
    }

    /** 쓰기마다 60초가 걸려도 저장 없이 두 번 이어 쓰지 않는다. 생존 표시는 120초다. */
    @Test
    fun `slow writes are separated by a sign of life`() {
        client.onWrite = { time += 60.seconds; client.events += "slow" }
        store.onKeepAlive = { client.events += "kept"; KeepAlive.KEPT }
        run(text("가"), text("나"), event(TextEvent.Completed))
        assertEquals(
            listOf("accepted STREAMING", "slow", "kept", "delta 가", "slow", "kept", "delta 나", "slow", "kept", "finished COMPLETED", "slow"),
            client.events,
        )
    }

    @Test
    fun `answer ended by another request closes the call without finished`() {
        store.onKeepAlive = { KeepAlive.ENDED }
        run(text("부분"))
        assertEquals(AnswerState.STREAMING, store.lastAnswer.answer?.state, "이미 끝난 답변을 다시 끝내지 않는다")
        assertEquals(listOf("accepted STREAMING", "delta 부분"), client.events)
        assertTrue(closed)
    }

    @Test
    fun `database trouble while saving does not stop the answer`(output: CapturedOutput) {
        var failures = 2
        store.onKeepAlive = { if (failures-- > 0) throw DataAccessResourceFailureException("비밀 글") else KeepAlive.KEPT }
        run(text("비밀 글"), silence(6), event(TextEvent.Completed))
        assertEquals(listOf<String?>("비밀 글"), store.kept)
        assertEnded(AnswerState.COMPLETED, null, "비밀 글")
        assertFalse("비밀 글" in output.all, output.all)
    }

    @Test
    fun `ending is retried and finished is sent once`() {
        var failures = 2
        store.beforeFinish = { if (failures-- > 0) throw DataAccessResourceFailureException("테스트 장애") }
        run(text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.COMPLETED, null, "답")
        assertEquals(1, client.events.count { it.startsWith("finished") })
    }

    @Test
    fun `answer that cannot be saved is not announced`() {
        store.beforeFinish = { throw DataAccessResourceFailureException("테스트 장애") }
        run(text("답"), event(TextEvent.Completed))
        assertEquals(listOf("accepted STREAMING", "delta 답"), client.events)
        assertEquals(1, starts)
    }

    @Test
    fun `client that is gone before the call means nothing was sent`() {
        client.disconnectAt = "accepted"
        run(text("답"))
        assertEnded(AnswerState.FAILED, AnswerReason.NOT_SENT, "")
        assertEquals(0, starts)
    }

    @Test
    fun `client that leaves closes the call and keeps the received text`() {
        client.disconnectAt = "delta 둘"
        run(text("하나"), text("둘"), text("셋"))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.CLIENT_DISCONNECTED, "하나둘")
    }

    @Test
    fun `silent client is noticed by the heartbeat`() {
        client.disconnectAt = "heartbeat"
        run()
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.CLIENT_DISCONNECTED, "")
        assertEquals(10.seconds, elapsed)
    }

    @Test
    fun `client that leaves at the end does not change the answer`() {
        client.disconnectAt = "finished"
        run(text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.COMPLETED, null, "답")
    }

    @Test
    fun `stopping server keeps the received text`() {
        run(text("부분"), { streamer.stopping = true; null })
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.SERVER_STOPPED, "부분")
    }

    @Test
    fun `stopping server does not start a call`() {
        streamer.stopping = true
        run(text("답"))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.SERVER_STOPPED, "")
        assertEquals(0, starts)
    }

    @Test
    fun `limit is recorded even when the answer cannot be ended`() {
        store.beforeFinish = { throw DataAccessResourceFailureException("테스트 장애") }
        run(event(TextEvent.Failed(TextFailure.LIMIT_REACHED, TextLimit(LimitKind.USAGE_LIMIT, Duration.ofMinutes(7)))))
        assertEquals(listOf("FAKE USAGE_LIMIT PT7M"), limits.pauses)
    }

    @Test
    fun `answer is ended even when the limit cannot be recorded`() {
        limits.failing = true
        run(text("부분"), event(TextEvent.Failed(TextFailure.LIMIT_REACHED, TextLimit(LimitKind.RATE_LIMIT))))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.LIMIT_REACHED, "부분")
    }

    @Test
    fun `pause is kept between one minute and a day`() {
        fun pause(kind: LimitKind, seconds: Long?) = TextLimit(kind, seconds?.let(Duration::ofSeconds)).pause
        assertEquals(Duration.ofHours(1), pause(LimitKind.USAGE_LIMIT, null))
        assertEquals(Duration.ofMinutes(1), pause(LimitKind.RATE_LIMIT, null))
        assertEquals(Duration.ofMinutes(1), pause(LimitKind.USAGE_LIMIT, 0))
        assertEquals(Duration.ofSeconds(61), pause(LimitKind.RATE_LIMIT, 61))
        assertEquals(Duration.ofHours(24), pause(LimitKind.USAGE_LIMIT, Long.MAX_VALUE / 1000))
    }

    /** 큰 phase 가 먼저 멈춘다. 순서가 바뀌면 웹 서버가 끝나지 않는 답변을 30초 기다린다. */
    @Test
    fun `answers are told before the web server waits for them`() {
        val shutdown = StreamShutdown(listOf(streamer))
        assertTrue(shutdown.phase > WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE)
        shutdown.start()
        shutdown.stop()
        run(text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.SERVER_STOPPED, "")

        shutdown.start()
        run(text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.COMPLETED, null, "답")
    }

    /** 어댑터가 약속과 다르게 예외를 던져도 답변을 끝내고 밖으로 던지지 않는다. */
    @Test
    fun `unexpected failure is an unknown result`(output: CapturedOutput) {
        run(text("비밀 글"), { error("비밀 글") })
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.RESPONSE_LOST, "비밀 글")
        assertFalse("비밀 글" in output.all, output.all)
    }

    @Test
    fun `tool call that was never offered is a provider error`() {
        run(search)
        assertEnded(AnswerState.FAILED, AnswerReason.PROVIDER_ERROR, "")
        run(text("부분"), search)
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.PROVIDER_ERROR, "부분")
    }

    /** P2-31. 도구를 써도 답변은 하나이고, 앞뒤의 글과 알림이 한 스트림으로 온다. */
    @Test
    fun `tool notices and the text around them are one answer`() {
        withTools { NOTHING_FOUND }
        run(text("찾아볼게요."), search, text("없습니다."), event(TextEvent.Completed))
        assertEnded(AnswerState.COMPLETED, null, "찾아볼게요.\n\n없습니다.")
        assertEquals(
            listOf("tool search_web STARTED", "tool search_web DONE", "delta \n\n없습니다.", "finished COMPLETED"),
            client.events.takeLast(4),
        )
        assertEquals(2, starts)
    }

    /** 도구를 기다리는 동안에도 저장하고 중지를 본다. 멈추면 도구를 끊고 공급사를 더 부르지 않는다. */
    @Test
    fun `stop while a tool runs ends the answer`() {
        store.onKeepAlive = { if (searching.count == 0L) KeepAlive.STOP_REQUESTED else KeepAlive.KEPT }
        runCutTool()
        assertEnded(AnswerState.STOPPED, null, "부분")
    }

    @Test
    fun `client that leaves while a tool runs ends the answer`() {
        client.disconnectAt = "heartbeat"
        runCutTool()
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.CLIENT_DISCONNECTED, "부분")
    }

    @Test
    fun `client that leaves at a tool notice ends the answer`() {
        withTools { NOTHING_FOUND }
        client.disconnectAt = "tool"
        run(text("부분"), search, text("답"))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.CLIENT_DISCONNECTED, "부분")
        assertEquals(1, starts)
    }

    @Test
    fun `requests are counted in the log when tools were used`(output: CapturedOutput) {
        withTools { NOTHING_FOUND }
        run(text("비밀 글"), search, search, text("답"), event(TextEvent.Completed))
        assertTrue("답변 ${store.lastAnswer.id} 공급사 요청 3번 상태 COMPLETED" in output, output.all)
        run(text("비밀 글"), event(TextEvent.Completed))
        assertFalse("${store.lastAnswer.id}" in output, output.all)
        assertFalse("비밀 글" in output || "바다" in output, output.all)
    }

    @Test
    fun `rejection after a tool round is stored and sends no further request`() {
        withTools { NOTHING_FOUND }
        run(text("부분"), search, event(TextEvent.Failed(TextFailure.REJECTED)), text("답"))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.REJECTED, "부분")
        assertEquals("finished INTERRUPTED", client.events.last())
        assertEquals(2, starts)
        assertEquals(emptyList<String>(), limits.pauses)
    }

    /** 검색하는 서버라도 도구를 주지 않기로 한 답변에는 규칙도, 내장 검색도 보내지 않는다. */
    @Test
    fun `an answer without tools gets none`() {
        withTools { NOTHING_FOUND }
        run(text("답"), event(TextEvent.Completed))
        assertEquals(listOf("search_web", "read_page"), sent.tools.map { it.name })
        run(text("답"), event(TextEvent.Completed), offered = AnswerTools.NONE)
        assertEquals(Triple("지시", 0, 0), Triple(sent.instructions, sent.tools.size, sent.webSearchLimit))
        assertEnded(AnswerState.COMPLETED, null, "답")
        // 주지 않은 도구를 불러도 실행하지 않는다
        run(search, text("답"), offered = AnswerTools.NONE)
        assertEnded(AnswerState.FAILED, AnswerReason.PROVIDER_ERROR, "")
        assertEquals(3, starts)
    }

    /** 도구를 쓰기 전의 글만 남은 답변을 완료로 보이지 않는다. */
    @Test
    fun `completion without new text after a tool is a provider error`() {
        withTools { NOTHING_FOUND }
        run(text("찾아볼게요."), search, event(TextEvent.Completed))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.PROVIDER_ERROR, "찾아볼게요.")
        run(text("찾아볼게요."), search, text("답"), search, text(" \n"), event(TextEvent.Completed))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.PROVIDER_ERROR, "찾아볼게요.\n\n답\n\n \n")
        run(search, event(TextEvent.Completed))
        assertEnded(AnswerState.FAILED, AnswerReason.PROVIDER_ERROR, "")
    }

    /** P2-31. 저장 주기가 오기 전에 도구가 끝나도, 그사이 커밋된 중지를 보고 보내지 않는다. */
    @Test
    fun `stop saved while a tool ran is seen before the next round`() {
        var stopped = false
        store.onKeepAlive = { if (stopped) KeepAlive.STOP_REQUESTED else KeepAlive.KEPT }
        withTools { stopped = true; NOTHING_FOUND }
        run(text("부분"), search, text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.STOPPED, null, "부분")
        assertEquals(1, starts)
    }

    /** 중지됐는지, 만료됐는지 모르는 동안에는 보내지 않는다. */
    @Test
    fun `next round is not sent while the database does not answer`() {
        var down = false
        store.onKeepAlive = {
            if (down) {
                time += 3.minutes
                throw DataAccessResourceFailureException("테스트 장애")
            }
            KeepAlive.KEPT
        }
        withTools { down = true; NOTHING_FOUND }
        run(text("부분"), search, text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.RESPONSE_LOST, "부분")
        assertEquals(1, starts)
    }

    @Test
    fun `next round is sent when the database answers again`() {
        withTools { NOTHING_FOUND }
        var failures = 1
        limits.remaining = { if (failures-- > 0) throw DataAccessResourceFailureException("테스트 장애") else null }
        run(text("부분"), search, text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.COMPLETED, null, "부분\n\n답")
        assertEquals(-1, failures, "다시 확인한 뒤에 한 번 보낸다")
        assertEquals(2, starts)
    }

    /** 도구를 쓰는 동안 다른 답변이 한도에 닿았다. */
    @Test
    fun `next round is not sent while the provider is paused`() {
        withTools { NOTHING_FOUND }
        limits.remaining = { Duration.ofMinutes(5) }
        run(text("부분"), search, text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.LIMIT_REACHED, "부분")
        assertEquals(1, starts)
        assertEquals(emptyList<String>(), limits.pauses)
    }

    @Test
    fun `server that stops right before the next round sends nothing more`() {
        withTools { NOTHING_FOUND }
        limits.remaining = { streamer.stopping = true; null }
        run(text("부분"), search, text("답"), event(TextEvent.Completed))
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.SERVER_STOPPED, "부분")
        assertEquals(1, starts)
    }

    /** 이미 보낸 요청은 끝까지 받고, 다음 요청의 직전에만 묻는다. */
    @Test
    fun `next round is not sent while the caller holds it`() {
        withTools { NOTHING_FOUND }
        var asked = 0
        run(text("부분"), search, text("답"), search, text("끝"), event(TextEvent.Completed)) { ++asked == 2 }
        assertEnded(AnswerState.INTERRUPTED, AnswerReason.SERVER_STOPPED, "부분\n\n답")
        assertEquals(2 to 2, starts to asked)
    }

    @Test
    fun `next round waits until the caller can say whether it is held`() {
        withTools { NOTHING_FOUND }
        var asked = 0
        run(text("부분"), search, text("답"), event(TextEvent.Completed)) {
            if (++asked < 3) throw DataAccessResourceFailureException("테스트 장애")
            false
        }
        assertEnded(AnswerState.COMPLETED, null, "부분\n\n답")
        assertEquals(2 to 3, starts to asked)
    }

    private val searching = CountDownLatch(1)

    /** 끝나지 않는 검색을 하는 답변. 검색하는 동안 시계는 실제보다 20배 빠르게 간다. */
    private fun runCutTool() {
        val interrupted = CountDownLatch(1)
        withTools {
            searching.countDown()
            try {
                while (true) {
                    Thread.sleep(50)
                    time += 1.seconds
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                interrupted.countDown()
            }
            SearchOutcome.Failed(ToolFailure.SEARCH_UNAVAILABLE)
        }
        run(text("부분"), search, text("답"))
        assertTrue(interrupted.await(5, SECONDS), "검색을 끊는다")
        assertEquals(1, starts)
    }

    private val search = event(TextEvent.ToolCalls(listOf(ToolCall("id", "search_web", mapOf("query" to "바다"))), carry = null))

    private fun withTools(outcome: () -> SearchOutcome) {
        val search = object : SearchPort {
            override val provider = SearchProvider.FAKE

            override fun search(query: SearchQuery) = outcome()
        }
        val pages = object : PagePort {
            override val provider = PageProvider.FAKE

            override fun read(url: WebUrl): PageOutcome = error("읽지 않는다")
        }
        streamer = AnswerStreamer(store, limits, provider, time, SearchTools(search, pages, MemorySearchLog()))
    }

    private val provider = object : TextPort {
        override val provider = TextProvider.FAKE
        override val model = "scripted"
        override fun start(request: TextRequest): TextStream {
            starts++
            sent = request
            closed = false
            return Script()
        }
    }
    private lateinit var sent: TextRequest
    private var streamer = AnswerStreamer(store, limits, provider, time)
    private var steps = ArrayDeque<() -> TextEvent?>()
    private var elapsed = kotlin.time.Duration.ZERO

    /** 차례로 내고, 다 내면 기다린 만큼 시계를 돌리며 침묵한다. */
    private inner class Script : TextStream {
        private var waited = 0L

        override fun next(wait: Duration): TextEvent? {
            check(!closed) { "닫은 뒤에 읽었다" }
            // 끝나지 않는 고리에서 테스트가 멈춰 있지 않게 한다
            check(waited++ < 10_000)
            val step = steps.removeFirstOrNull()
            if (step == null) time += wait.toKotlinDuration()
            return step?.invoke()
        }

        override fun close() {
            closed = true
        }
    }

    private fun event(event: TextEvent): () -> TextEvent? = { event }

    private fun text(text: String) = event(TextEvent.Delta(text))

    /** 1초씩 [seconds] 번 사건 없이 지나간다. */
    private fun silence(seconds: Int): () -> TextEvent? = {
        time += 1.seconds
        if (seconds > 1) steps.addFirst(silence(seconds - 1))
        null
    }

    private fun run(vararg script: () -> TextEvent?, offered: AnswerTools = AnswerTools.ALL, isHeld: () -> Boolean = { false }) {
        steps = ArrayDeque(script.toList())
        closed = false
        val turn = store.appendTurn(conversation, Question("질문", "질문", template = null), TextProvider.FAKE, "scripted", 0)
        val startsBefore = starts
        val startedAt = time.markNow()
        val request = TextRequest(UUID.randomUUID(), UsePurpose.USER_REQUEST, "지시", emptyList())
        streamer.stream(turn, request, client, offered, isHeld)
        elapsed = startedAt.elapsedNow()
        assertEquals(starts > startsBefore, closed, "시작한 호출은 어떻게 끝나도 닫는다")
    }

    private fun assertEnded(state: AnswerState, reason: AnswerReason?, text: String) {
        val answer = store.lastAnswer
        assertEquals(state, answer.answer?.state)
        assertEquals(reason, answer.answer?.reason)
        assertEquals(text, answer.text)
    }

    private class RecordingLimits : TextLimitStore {
        val pauses = mutableListOf<String>()
        var failing = false

        /** 다른 답변이 적은 멈춤. 던지면 DB 장애다. */
        var remaining: () -> Duration? = { null }

        override fun remainingPause(provider: TextProvider): Duration? = remaining()

        override fun pause(provider: TextProvider, kind: LimitKind, duration: Duration) {
            if (failing) throw DataAccessResourceFailureException("테스트 장애")
            pauses += "$provider $kind $duration"
        }
    }

    private companion object {
        val NOTHING_FOUND = SearchOutcome.Found(emptyList())
    }
}
