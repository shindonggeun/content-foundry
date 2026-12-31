package foundry.domainlayer.text.adapter.out.chatgpt

import com.sun.net.httpserver.HttpExchange
import foundry.domainlayer.connection.adapter.`in`.cli.captureChatGptOutput
import foundry.domainlayer.connection.adapter.out.chatgpt.Endpoints
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.application.service.ChatGptAccess
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.domainlayer.search.adapter.out.http.PageFetcher
import foundry.domainlayer.search.adapter.out.http.WebGet
import foundry.domainlayer.search.adapter.out.http.SearchConfig
import foundry.domainlayer.search.adapter.out.http.SearchMode
import foundry.domainlayer.search.adapter.out.http.SearchSettings
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.text.adapter.out.fake.FakeText
import foundry.domainlayer.text.application.service.ToolLoop
import foundry.domainlayer.text.application.port.out.TextStream
import foundry.domainlayer.text.domain.model.LimitKind
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextMessage
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.TextRole
import foundry.domainlayer.text.domain.model.ToolResult
import foundry.domainlayer.text.domain.model.ToolSpec
import foundry.domainlayer.text.domain.model.ToolTurn
import foundry.support.ChatGptFixture
import foundry.support.Contracts
import foundry.support.FakeAuthServer
import foundry.support.FakeWeb
import foundry.support.MemorySearchLog
import foundry.support.reply
import foundry.support.sendEvents
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import javax.net.ssl.SSLContext
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

/**
 * 가짜 서버로 보는 요청의 모양과 응답의 해석. 토큰, 대화 글, 공급사의 오류 문장에는 모두 `canary` 가 들어 있고
 * [ChatGptFixture] 가 출력에 없는지 본다.
 */
class ChatGptTextTest : ChatGptFixture() {
    private val text by lazy { chatGpt(server.endpoints) }

    @AfterEach
    fun close() = text.close()

    @Test
    fun `answer arrives in pieces and ends once`() {
        connect()
        respond(CREATED, delta("안녕"), delta("하세요 canary"), COMPLETED)
        val stream = start()
        assertEquals(listOf("progress", "안녕", "하세요 canary", "completed"), read(stream))
        assertNull(stream.next(Duration.ofMillis(1)))
        assertEquals(1, server.responseRequests.size)
    }

    /** 토큰을 얻는 스레드에서는 부른 쪽의 트랜잭션이 보이지 않는다. */
    @Test
    fun `call inside a transaction is refused before the token is read`() {
        connect()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        try {
            assertThrows<IllegalStateException> { start() }
            assertThrows<IllegalStateException> { FakeText().start(request()) }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }
        assertEquals(0, server.responseRequests.size)
    }

    @Test
    fun `request carries the conversation and asks not to store it`() {
        connect()
        respond(COMPLETED)
        read(start())
        val (headers, body) = server.responseRequests.single()
        assertEquals("Bearer access-canary-1", headers.getFirst("Authorization"))
        assertEquals("application/json", headers.getFirst("Content-Type"))
        assertEquals("text/event-stream", headers.getFirst("Accept"))
        val expected = """
            {"model":"gpt-test-1","store":false,"stream":true,"instructions":"지시 canary","input":[
              {"role":"user","content":[{"type":"input_text","text":"질문1 canary"}]},
              {"role":"assistant","content":[{"type":"output_text","text":"답1 canary"}]},
              {"role":"user","content":[{"type":"input_text","text":"질문2 canary"}]}]}
        """
        assertEquals(Contracts.json.readTree(expected), body)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "'' | '' | {}",
            """pro | '' | {"mode":"pro"}""",
            """'' | xhigh | {"effort":"xhigh"}""",
            """pro | max | {"mode":"pro","effort":"max"}""",
        ],
    )
    fun `request includes only the configured reasoning fields`(mode: String, effort: String, expected: String) {
        connect()
        respond(COMPLETED)
        val options = TextSettings(TextProvider.CHATGPT, "gpt-test-1", mode, effort).reasoning()
        chatGpt(server.endpoints, reasoning = options).use { read(it.start(request())) }

        val sent = server.responseRequests.single().second
        if (options.isEmpty()) assertFalse(sent.has("reasoning"))
        else assertEquals(Contracts.json.readTree(expected), sent["reasoning"])
    }

    /** 형식은 시험 도구가 보낸 것과 같다. 구독으로는 확인하지 못했다(#33). */
    @Test
    fun `offered tools are functions with required strings`() {
        connect()
        respond(COMPLETED)
        read(text.start(request(tools = listOf(ToolSpec("read_page", "읽는다", mapOf("url" to "주소"))))))
        val body = server.responseRequests.single().second
        val expected = """
            {"tools":[{"type":"namespace","name":"research","description":"조사에 쓰는 도구","tools":[
              {"type":"function","name":"read_page","description":"읽는다","strict":true,"parameters":
                {"type":"object","additionalProperties":false,"required":["url"],
                 "properties":{"url":{"type":"string","description":"주소"}}}}]}],
             "parallel_tool_calls":false,"include":["reasoning.encrypted_content"]}
        """
        val added = listOf("tools", "parallel_tool_calls", "include").associateWith { body[it] }
        assertEquals(Contracts.json.readTree(expected), Contracts.json.valueToTree(added))
        assertEquals(3, body["input"].size())
    }

    /** 추론과 호출은 받은 그대로 돌려주고 결과를 그 뒤에 붙인다. */
    @Test
    fun `configuration and encrypted reasoning continue through the final tool round`() =
        chatGpt(server.endpoints, reasoning = mapOf("mode" to "pro", "effort" to "high")).use { configured ->
            assertToolContinuation(configured)
        }

    private fun assertToolContinuation(configured: ChatGptText) {
        connect()
        val reasoning = """{"type":"reasoning","id":"rs_1","encrypted_content":"canary","summary":[]}"""
        val call = functionCall("""{\"url\":\"https://a.example.test/\",\"page\":2}""")
        respond(CREATED, itemDone(reasoning), delta("볼게요"), itemDone(call), COMPLETED)
        val tools = listOf(ToolSpec("read_page", "읽는다", mapOf("url" to "주소")))
        val stream = configured.start(request(tools = tools))
        assertEquals(listOf("progress", "progress", "볼게요", "progress"), List(4) { (stream.next(WAIT) as? TextEvent.Delta)?.text ?: "progress" })
        val round = stream.next(WAIT) as TextEvent.ToolCalls
        val asked = round.calls.single()
        assertEquals(listOf("call_1", "read_page"), listOf(asked.id, asked.name))
        assertEquals(mapOf("url" to "https://a.example.test/"), asked.arguments, "문자열이 아닌 인자는 버린다")
        assertNull(stream.next(Duration.ofMillis(1)))

        respond(COMPLETED)
        val result = ToolResult(asked.id, mapOf("text" to "본문 \"canary\"", "title" to null, "truncated" to false))
        read(configured.start(request(turns = listOf(ToolTurn(round.carry, listOf(result))))))
        val (initial, body) = server.responseRequests.map { it.second }
        val options = Contracts.json.readTree("""{"mode":"pro","effort":"high"}""")
        assertEquals(options, initial["reasoning"])
        assertEquals(options, body["reasoning"])
        assertEquals(listOf("reasoning.encrypted_content"), initial["include"].values().map { it.asString() })
        val input = body["input"].values().toList()
        assertEquals(6, input.size)
        assertFalse(listOf("tools", "include").any(body::has), "도구를 더 주지 않는 마지막 왕복이다")
        assertEquals(listOf(reasoning, call).map(Contracts.json::readTree), input.subList(3, 5))
        assertEquals(listOf("function_call_output", "call_1"), listOf(input[5]["type"], input[5]["call_id"]).map { it.asString() })
        assertEquals(
            Contracts.json.readTree("""{"text":"본문 \"canary\"","title":null,"truncated":false}"""),
            Contracts.json.readTree(input[5]["output"].asString()),
        )
    }

    @Test
    fun `whole output in the completion event wins`() {
        connect()
        respond(
            itemDone(functionCall("{}", "call_old")),
            """{"type":"response.completed","response":{"output":[${functionCall("{}", "call_new")}]}}""",
        )
        val stream = start()
        stream.next(WAIT)
        assertEquals("call_new", (stream.next(WAIT) as TextEvent.ToolCalls).calls.single().id)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "canary", "[]", "3", "null", """{\"url\":3}"""])
    fun `arguments that cannot be read are empty`(arguments: String) {
        connect()
        respond(itemDone(functionCall(arguments)), COMPLETED)
        val stream = start()
        stream.next(WAIT)
        assertEquals(emptyMap<String, String>(), (stream.next(WAIT) as TextEvent.ToolCalls).calls.single().arguments)
    }

    /** 끝까지 받지 못한 호출은 부르지 않는다. */
    @Test
    fun `call without completion is lost`() {
        connect()
        respond(itemDone(functionCall("{}")))
        assertEquals(listOf("progress", "lost"), read(start()))
    }

    @Test
    fun `characters split between network chunks are not broken`() {
        connect()
        server.onRespond = { exchange ->
            exchange.sendEvents()
            "data: ${delta("한\uD83C\uDFAC글")}\n\ndata: $COMPLETED\n\n".toByteArray().forEach {
                exchange.responseBody.write(it.toInt())
                exchange.responseBody.flush()
            }
        }
        assertEquals(listOf("한\uD83C\uDFAC글", "completed"), read(start()))
    }

    @ParameterizedTest
    @CsvSource(
        "429, subscription_sharing_usage_limit_exceeded, 120, USAGE_LIMIT, PT2M",
        "429, subscription_sharing_usage_limit_exceeded, , USAGE_LIMIT, PT1H",
        "429, rate_limit_exceeded, , RATE_LIMIT, PT1M",
        "429, rate_limit_exceeded, 'Wed, 21 Oct 2026 07:28:00 GMT', RATE_LIMIT, PT1M",
        "429, Something canary, -5, USAGE_LIMIT, PT1H",
        "400, rate_limit_exceeded, 90, RATE_LIMIT, PT1M30S",
    )
    fun `limit is reported with its pause`(status: Int, code: String, retryAfter: String?, kind: LimitKind, pause: String) {
        connect()
        server.onRespond = { exchange ->
            retryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
            exchange.reply(status, """{"error":{"code":"$code","message":"canary"}}""")
        }
        val failed = readFailure(start())
        assertEquals(TextFailure.LIMIT_REACHED, failed.reason)
        assertEquals(kind to Duration.parse(pause), failed.limit!!.let { it.kind to it.pause })
        assertEquals(1, server.responseRequests.size, "다시 보내지 않는다")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"type":"error","code":"rate_limit_exceeded","message":"canary"}""",
            """{"type":"error","error":{"code":"rate_limit_exceeded","message":"canary"}}""",
            """{"type":"response.failed","response":{"error":{"code":"rate_limit_exceeded","message":"canary"}}}""",
        ],
    )
    fun `limit inside the stream is reported after the received text`(event: String) {
        connect()
        respond(delta("부분"), event)
        val stream = start()
        assertEquals("부분", (stream.next(WAIT) as TextEvent.Delta).text)
        val failed = stream.next(WAIT) as TextEvent.Failed
        assertEquals(TextFailure.LIMIT_REACHED, failed.reason)
        assertEquals(LimitKind.RATE_LIMIT, failed.limit!!.kind)
    }

    @ParameterizedTest
    @CsvSource(
        "401, invalid_api_key, RELOGIN_REQUIRED",
        "403, subscription_sharing_user_not_eligible, NOT_ELIGIBLE",
        "403, forbidden, REJECTED",
        "400, model_not_found, REJECTED",
        "400, opaque_canary, REJECTED",
        "302, moved, PROVIDER_ERROR",
        "500, server_error, PROVIDER_ERROR",
        "503, , PROVIDER_ERROR",
    )
    fun `rejected request logs only the local failure reason and HTTP status`(status: Int, code: String?, reason: TextFailure, output: CapturedOutput) {
        connect()
        val body = code?.let { """{"error":{"code":"$it","message":"canary"}}""" } ?: "<html>canary"
        server.onRespond = { it.reply(status, body) }
        val failed = readFailure(start())
        assertEquals(reason, failed.reason)
        assertNull(failed.limit)
        assertEquals(1, server.responseRequests.size)
        assertTrue("HTTP $status 사유 $reason" in output.all)
        if (code != null) assertFalse(code in output.all)
        assertEquals(ConnectionStatus.CONNECTED, store.find()!!.status, "연결 상태는 바꾸지 않는다")
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{"type":"response.failed","response":{"error":{"code":"server_error","message":"canary"}}} | PROVIDER_ERROR""",
            """{"type":"response.failed","response":{"error":null}} | PROVIDER_ERROR""",
            """{"type":"error"} | PROVIDER_ERROR""",
            """{"type":"response.refusal.delta","delta":"canary"} | REFUSED""",
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}} | INCOMPLETE""",
        ],
    )
    fun `failure inside the stream has a reason`(event: String, reason: TextFailure) {
        connect()
        respond(event, COMPLETED)
        assertEquals(reason, readFailure(start()).reason)
    }

    private val tokenMarker = "redaction-stream-token-731"
    private val accountMarker = "redaction-stream-account-824"
    private val conversationMarker = "redaction-stream-conversation-956"

    private fun assertRedacted(text: String) {
        assertFalse(tokenMarker in text, "스트림 토큰 노출")
        assertFalse(accountMarker in text, "스트림 계정 식별자 노출")
        assertFalse(conversationMarker in text, "스트림 대화 원문 노출")
    }

    // 매개변수는 테스트 보고서에 표시되므로 오류 본문은 테스트 안에서만 만든다.
    @ParameterizedTest
    @ValueSource(strings = ["error", "response.failed"])
    fun `stream errors after partial text log only the local failure`(type: String, output: CapturedOutput) {
        connect()
        val error = Contracts.json.writeValueAsString(
            mapOf(
                "code" to "server_error", "message" to conversationMarker,
                "access_token" to tokenMarker, "account_id" to accountMarker,
            ),
        )
        val event = if (type == "error") """{"type":"error","error":$error}"""
        else """{"type":"response.failed","response":{"error":$error}}"""
        respond(delta(conversationMarker), event, COMPLETED)
        val diagnostics = captureChatGptOutput {
            start().use { stream ->
                val partial = stream.next(WAIT)
                assertTrue(partial is TextEvent.Delta && partial.text == conversationMarker, "부분 응답이 다릅니다")
                val failed = readFailure(stream)
                assertEquals(TextFailure.PROVIDER_ERROR, failed.reason)
                assertNull(failed.limit)
                assertTrue(stream.next(Duration.ZERO) == null, "오류 뒤에 추가 사건이 있습니다")
            }
        }
        assertEquals(1, server.responseRequests.size)
        assertTrue("HTTP 200 사유 PROVIDER_ERROR" in diagnostics)
        assertRedacted(diagnostics)
        assertRedacted(output.all)
    }

    @Test
    fun `stream redaction failures omit the captured log from diagnostics`() {
        for (marker in listOf(tokenMarker, accountMarker, conversationMarker)) {
            val failure = assertThrows<AssertionError> { assertRedacted("응답 오류 $marker") }
            assertRedacted(failure.stackTraceToString())
        }
    }

    @Test
    fun `reasoning rejected over HTTP ends the request once without exposing details`() {
        connect()
        server.onRespond = {
            it.reply(400, """{"error":{"code":"provider_canary","param":"reasoning.effort","message":"canary"}}""")
        }
        chatGpt(server.endpoints, reasoning = mapOf("effort" to "max")).use { configured ->
            configured.start(request()).use { stream ->
                assertEquals(TextFailure.REJECTED, readFailure(stream).reason)
                assertNull(stream.next(Duration.ZERO))
            }
        }
        assertEquals(1, server.responseRequests.size)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        """{"type":"error","code":"provider_canary","param":"reasoning.mode","message":"canary"}""",
        """{"type":"error","error":{"code":"unsupported_value","param":"reasoning.effort","message":"canary"}}""",
        """{"type":"response.failed","response":{"error":{"code":"invalid_request_error","message":"canary"}}}""",
    ])
    fun `reasoning rejected in the stream is a terminal rejection`(event: String) {
        connect()
        respond(delta("부분"), event, COMPLETED)
        chatGpt(server.endpoints, reasoning = mapOf("mode" to "pro")).use { configured ->
            configured.start(request()).use { stream ->
                assertEquals("부분", (stream.next(WAIT) as TextEvent.Delta).text)
                val failure = stream.next(WAIT) as TextEvent.Failed
                assertEquals(TextFailure.REJECTED, failure.reason)
                assertNull(failure.limit)
                assertNull(stream.next(Duration.ZERO))
            }
        }
        assertEquals(1, server.responseRequests.size)
    }

    @ParameterizedTest
    @CsvSource(
        "401, invalid_api_key, RELOGIN_REQUIRED",
        "403, subscription_sharing_user_not_eligible, NOT_ELIGIBLE",
        "200, subscription_sharing_user_not_eligible, NOT_ELIGIBLE",
        "400, rate_limit_exceeded, LIMIT_REACHED",
        "200, subscription_sharing_usage_limit_exceeded, LIMIT_REACHED",
    )
    fun `specific provider failures take precedence over a reasoning parameter`(
        status: Int, code: String, reason: TextFailure, output: CapturedOutput,
    ) {
        connect()
        val error = """{"code":"$code","param":"reasoning.effort","type":"type_canary","message":"canary"}"""
        if (status == 200) respond("""{"type":"response.failed","response":{"error":$error}}""")
        else server.onRespond = { it.reply(status, """{"error":$error}""") }

        chatGpt(server.endpoints, reasoning = mapOf("effort" to "max")).use { configured ->
            configured.start(request()).use { stream ->
                val failure = readFailure(stream)
                assertEquals(reason, failure.reason)
                assertEquals(reason == TextFailure.LIMIT_REACHED, failure.limit != null)
            }
        }
        assertTrue("HTTP $status 사유 $reason" in output.all)
        assertFalse(code in output.all)
        assertFalse("reasoning.effort" in output.all)
        assertFalse("추론 설정을 거절했습니다" in output.all)
        assertEquals(1, server.responseRequests.size)
    }

    @Test
    fun `generic stream rejection is logged without attributing it to reasoning`(output: CapturedOutput) {
        connect()
        respond("""{"type":"response.failed","response":{"error":{"type":"invalid_request_error","message":"canary"}}}""")
        chatGpt(server.endpoints, reasoning = mapOf("mode" to "pro")).use { configured ->
            configured.start(request()).use { stream ->
                assertEquals(TextFailure.REJECTED, readFailure(stream).reason)
            }
        }
        assertTrue("ChatGPT 가 요청을 거절했습니다." in output.all)
        assertFalse("추론 설정을 거절했습니다" in output.all)
        assertEquals(1, server.responseRequests.size)
    }

    @Test
    fun `connection cut in the middle is a lost response`() {
        connect()
        server.onRespond = { it.sendEvents(delta("부분")) }
        assertEquals(listOf("부분", "lost"), read(start()))
        assertEquals(1, server.responseRequests.size)
    }

    @Test
    fun `stream without a completion event is a lost response`() {
        connect()
        respond(delta("부분"), "not json canary", "[DONE]")
        assertEquals(listOf("부분", "lost"), read(start()))
    }

    @Test
    fun `connection closed before an answer is a lost response`() {
        connect()
        server.onRespond = {}
        assertEquals(listOf("lost"), read(start()))
        assertEquals(1, server.responseRequests.size)
    }

    @Test
    fun `refused connection means nothing was sent`() {
        connect()
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val unreachable = chatGpt(FakeAuthServer.endpoints("http://127.0.0.1:$closedPort"))
        assertEquals(TextFailure.PROVIDER_ERROR, readFailure(unreachable.start(request())).reason)
    }

    @Test
    fun `rejection is not lost when its body never comes`() {
        connect()
        val finish = CountDownLatch(1)
        server.onRespond = { exchange ->
            exchange.sendResponseHeaders(429, 100)
            finish.await(20, SECONDS)
        }
        val impatient = chatGpt(server.endpoints, errorBodyWait = Duration.ofMillis(100))
        assertEquals(TextFailure.LIMIT_REACHED, readFailure(impatient.start(request())).reason)
        finish.countDown()
    }

    @Test
    fun `response over eight megabytes is cut`() {
        connect()
        val comment = ":${"x".repeat(1024 * 1024 - 2)}\n".toByteArray()
        server.onRespond = { exchange ->
            exchange.sendEvents(delta("부분"))
            ignoreDisconnect { repeat(9) { exchange.responseBody.write(comment) } }
        }
        val stream = start()
        assertEquals("부분", (stream.next(WAIT) as TextEvent.Delta).text)
        assertEquals(TextFailure.TOO_LONG, (stream.next(WAIT) as TextEvent.Failed).reason)
    }

    @Test
    fun `refused access sends nothing`() {
        assertEquals(TextFailure.NOT_CONNECTED, readFailure(start()).reason)
        connect()
        assertEquals(TextFailure.NOT_OWNER, readFailure(start(requestedBy = UUID.randomUUID())).reason)
        assertEquals(TextFailure.CONSENT_REQUIRED, readFailure(start(UsePurpose.SCHEDULED_JOB)).reason)
        store.ownerActive = false
        connect()
        assertEquals(TextFailure.OWNER_INACTIVE, readFailure(start()).reason)
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `token that cannot be obtained sends nothing`() {
        connect(expiresIn = Duration.ZERO)
        server.onRefresh = { it.reply(503, "canary") }
        assertEquals(TextFailure.TOKEN_UNAVAILABLE, readFailure(start()).reason)

        store.failing = "find"
        assertEquals(TextFailure.TOKEN_UNAVAILABLE, readFailure(start()).reason, "DB 장애")
        store.failing = null

        connect(expiresIn = Duration.ZERO)
        server.onRefresh = { it.reply(400, """{"error":"invalid_grant","error_description":"canary"}""") }
        assertEquals(TextFailure.RELOGIN_REQUIRED, readFailure(start()).reason)
        assertEquals(0, server.responseRequests.size)
    }

    /** 갱신을 중단하면 이미 바뀐 refresh token 을 잃는다. */
    @Test
    fun `closing during a refresh keeps the new token and sends nothing`() {
        connect(expiresIn = Duration.ZERO)
        val refreshing = CountDownLatch(1)
        val answer = CountDownLatch(1)
        server.onRefresh = { exchange ->
            refreshing.countDown()
            answer.await(10, SECONDS)
            with(server) { exchange.replyTokens() }
        }
        val stream = start()
        assertTrue(refreshing.await(10, SECONDS))
        assertNull(stream.next(Duration.ofMillis(1)), "토큰을 기다리는 동안 막지 않는다")
        stream.close()

        val shutdown = CompletableFuture.runAsync(text::close, Thread::startVirtualThread)
        assertEquals(false, shutdown.isDone, "갱신이 끝날 때까지 닫지 않는다")
        answer.countDown()
        shutdown.get(10, SECONDS)
        assertEquals("refresh-canary-2", tokens!!.issued.refresh)
        assertNull(tokens!!.refreshStartedAt)

        // 닫힌 요청이 늦게 나가도 잡히게, 같은 클라이언트로 하나를 더 주고받은 뒤에 센다
        respond(COMPLETED)
        assertEquals(listOf("completed"), read(start()))
        assertEquals(1, server.responseRequests.size)
    }

    @Test
    fun `closing a running answer cancels only the call`() {
        connect()
        val cancelled = CountDownLatch(1)
        server.onRespond = { exchange ->
            exchange.sendEvents(delta("부분"))
            try {
                // 상대가 끊은 것은 여러 번 써 봐야 안다
                repeat(1_000) {
                    exchange.responseBody.write(":\n".toByteArray())
                    exchange.responseBody.flush()
                    Thread.sleep(10)
                }
            } catch (_: IOException) {
                cancelled.countDown()
            }
        }
        val stream = start()
        assertEquals("부분", (stream.next(WAIT) as TextEvent.Delta).text)
        stream.close()
        stream.close()
        assertTrue(cancelled.await(10, SECONDS))
        assertEquals("access-canary-1", tokens!!.issued.access)
    }

    private val history = MemorySearchLog()
    private val answer = UUID.randomUUID()
    private fun activity() = history.findByAnswer(UUID.randomUUID(), answer)

    @Test
    fun `hosted search requires ChatGPT text`() {
        assertThrows<IllegalArgumentException> { SearchConfig().searchPort(SearchSettings(SearchMode.CHATGPT, ""), FakeText()) }
    }

    private fun hosted(web: FakeWeb): List<TextEvent> {
        val pages = PageFetcher(WebGet(
            resolve = { listOf(InetAddress.getByName(if (it == "inner.example.test") "10.0.0.1" else "93.184.216.34")) },
            dial = { _, _ -> InetSocketAddress("127.0.0.1", web.port) },
            tls = SSLContext.getDefault(),
        ))
        val config = SearchConfig()
        val settings = SearchSettings(SearchMode.CHATGPT, "")
        val search = config.searchPort(settings, text)
        assertNull(search)
        assertTrue(config.pagePort(search, settings) is PageFetcher)
        val tools = checkNotNull(config.searchTools(settings, search, pages, history))
        val request = TextRequest(owner.userId, UsePurpose.USER_REQUEST, "조사", listOf(TextMessage(TextRole.USER, "http://user.example.test/")))
        return ToolLoop(text, tools.offer(request), tools.session(answer, request)).use { stream ->
            buildList {
                repeat(40) {
                    val event = checkNotNull(stream.next(WAIT))
                    add(event)
                    if (event is TextEvent.NextRound) event.start()
                    if (event is TextEvent.Completed || event is TextEvent.Failed || event is TextEvent.Lost) return@buildList
                }
                error("응답이 끝나지 않았다")
            }
        }
    }

    @Test
    fun `hosted citations commit together before reads and never bypass DNS or the allowlist`() {
        connect()
        val citation = """{"type":"url_citation","url":"http://news.example.test/","title":"뉴스"}"""
        val inner = """{"type":"url_citation","url":"http://inner.example.test/","title":"내부"}"""
        val message = """{"type":"message","content":[{"type":"output_text","annotations":[$citation,$inner]}]}"""
        val searches = (1..3).map { """{"type":"web_search_call","id":"s$it","status":"completed"}""" }
        val reads = listOf("news", "inner", "unknown", "user").map {
            functionCall("""{\"url\":\"http://$it.example.test/\"}""", it)
        }
        val output = (searches + message + reads).joinToString(",")
        server.onRespond = {
            if (server.responseRequests.size == 1) {
                it.sendEvents(
                    """{"type":"response.output_text.annotation.added","annotation":$citation}""",
                    itemDone(message), """{"type":"response.completed","response":{"output":[$output]}}""",
                )
            } else it.sendEvents(delta("완료"), COMPLETED)
        }
        FakeWeb().use { web ->
            assertEquals(TextEvent.Completed, hosted(web).last())
            assertEquals(2, web.requests.size)
        }
        val (first, second) = server.responseRequests.map { it.second }
        assertEquals("web_search", first.at("/tools/1/type").asString())
        assertEquals("read_page", first.at("/tools/0/tools/0/name").asString())
        assertFalse("search_web" in first.toString())
        assertEquals(3, first["max_tool_calls"].asInt())
        assertFalse(second.has("max_tool_calls"))
        assertEquals(1, second["tools"].size())
        val record = activity().searches.single()
        assertEquals(SearchProvider.CHATGPT, record.provider)
        assertEquals(listOf("뉴스", "내부"), record.results.map { it.title })
        assertEquals(listOf(null, ToolFailure.BLOCKED_ADDRESS, ToolFailure.URL_NOT_ALLOWED, null), activity().reads.map { it.reason })
        assertEquals(2, activity().reads.count { it.version != null })
    }

    @ParameterizedTest
    @ValueSource(strings = ["http", "stream", "call"])
    fun `policy rejection is visible without fallback or a fabricated result`(kind: String) {
        connect()
        val error = """{"code":"web_search_not_allowed","param":"tools[0]","message":"canary"}"""
        when (kind) {
            "http" -> server.onRespond = { it.reply(403, """{"error":$error}""") }
            "stream" -> respond("""{"type":"response.failed","response":{"error":$error}}""")
            else -> respond(itemDone("""{"type":"web_search_call","status":"failed"}"""), COMPLETED)
        }
        FakeWeb().use {
            val events = hosted(it)
            assertEquals(TextFailure.REJECTED, (events.last() as TextEvent.Failed).reason)
            val notice = events.filterIsInstance<TextEvent.Tool>().single().notice
            assertEquals("SEARCH_REJECTED", notice.reason)
            assertTrue("계정 정책" in notice.target)
            assertTrue(it.requests.isEmpty())
        }
        assertEquals(1, server.responseRequests.size)
        assertTrue(activity().searches.single().results.isEmpty())
    }

    @Test
    fun `citations are capped after normalization and never create a page version`() {
        connect()
        val annotations = (1..10).joinToString(",") {
            """{"type":"url_citation","url":"https://news.example.test/$it","title":"제목"}"""
        }
        respond(itemDone("""{"type":"message","content":[{"type":"output_text","annotations":[$annotations]}]}"""), COMPLETED)
        FakeWeb().use { assertEquals(TextEvent.Completed, hosted(it).last()) }
        assertEquals(8, activity().searches.single().results.size)
        assertTrue(activity().reads.isEmpty())
    }

    @Test
    fun `no page is fetched if citation storage fails`() {
        connect()
        history.beforeSave = { error("canary") }
        respond(
            """{"type":"response.output_text.annotation.added","annotation":{"type":"url_citation","url":"http://news.example.test/"}}""",
            itemDone(functionCall("""{\"url\":\"http://news.example.test/\"}""")), COMPLETED,
        )
        FakeWeb().use {
            assertEquals(TextFailure.PROVIDER_ERROR, (hosted(it).last() as TextEvent.Failed).reason)
            assertTrue(it.requests.isEmpty())
        }
        assertTrue(activity().searches.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["incomplete", "searching", "in_progress"])
    fun `unfinished hosted search cannot authorize a read`(status: String) {
        connect()
        respond(
            itemDone("""{"type":"web_search_call","status":"$status"}"""),
            """{"type":"response.output_text.annotation.added","annotation":{"type":"url_citation","url":"http://news.example.test/"}}""",
            itemDone(functionCall("""{\"url\":\"http://news.example.test/\"}""")), COMPLETED,
        )
        FakeWeb().use {
            assertEquals(TextFailure.INCOMPLETE, (hosted(it).last() as TextEvent.Failed).reason)
            assertTrue(it.requests.isEmpty())
        }
        assertTrue(activity().searches.isEmpty())
    }

    @Test
    fun `only final citations survive a replacement output`() {
        connect()
        respond(
            """{"type":"response.output_text.annotation.added","annotation":{"type":"url_citation","url":"http://news.example.test/"}}""",
            """{"type":"response.completed","response":{"output":[{"type":"web_search_call","status":"completed"}]}}""",
        )
        FakeWeb().use { assertEquals(TextEvent.Completed, hosted(it).last()) }
        assertTrue(activity().searches.single().results.isEmpty())
    }

    @Test
    fun `a namespace error is not a web search policy decision`() {
        connect()
        server.onRespond = { it.reply(400, """{"error":{"code":"invalid_value","param":"tools[0].name"}}""") }
        FakeWeb().use { assertEquals(TextFailure.REJECTED, (hosted(it).last() as TextEvent.Failed).reason) }
        assertTrue(activity().searches.isEmpty())
    }

    private fun chatGpt(
        endpoints: Endpoints,
        errorBodyWait: Duration = Duration.ofSeconds(10),
        reasoning: Map<String, String> = emptyMap(),
    ) = ChatGptText(
        endpoints, ChatGptAccess(store, file, OAuthClient(server.endpoints, clock), clock), "gpt-test-1", errorBodyWait, reasoning,
    )

    private fun request(
        purpose: UsePurpose = UsePurpose.USER_REQUEST,
        requestedBy: UUID = owner.userId,
        tools: List<ToolSpec> = emptyList(),
        turns: List<ToolTurn> = emptyList(),
    ) = TextRequest(
        requestedBy, purpose, "지시 canary",
        listOf(
            TextMessage(TextRole.USER, "질문1 canary"),
            TextMessage(TextRole.ASSISTANT, "답1 canary"),
            TextMessage(TextRole.USER, "질문2 canary"),
        ),
        tools, turns,
    )

    private fun start(purpose: UsePurpose = UsePurpose.USER_REQUEST, requestedBy: UUID = owner.userId) =
        text.start(request(purpose, requestedBy))

    private fun respond(vararg events: String) {
        server.onRespond = { exchange: HttpExchange ->
            exchange.sendEvents(*events)
            exchange.responseBody.close()
        }
    }

    /** 끝 사건까지 읽는다. */
    private fun read(stream: TextStream): List<String> {
        val seen = mutableListOf<String>()
        while (true) {
            when (val event = checkNotNull(stream.next(WAIT)) { "끝나지 않았다. 받은 사건 ${seen.size}개" }) {
                is TextEvent.Delta -> seen += event.text
                is TextEvent.Progress -> seen += "progress"
                is TextEvent.Completed -> return seen + "completed"
                is TextEvent.Failed -> return seen + "failed ${event.reason}"
                is TextEvent.Lost -> return seen + "lost"
                is TextEvent.Tool, is TextEvent.NextRound, is TextEvent.WebSearch, is TextEvent.ToolCalls -> error("도구를 주지 않았다")
            }
        }
    }

    private fun readFailure(stream: TextStream) = stream.next(WAIT) as TextEvent.Failed

    private fun ignoreDisconnect(write: () -> Unit) = try {
        write()
    } catch (_: IOException) {
    }

    private companion object {
        val WAIT: Duration = Duration.ofSeconds(10)
        const val CREATED = """{"type":"response.created","response":{"id":"resp_canary"}}"""
        const val COMPLETED = """{"type":"response.completed","response":{"status":"completed"}}"""

        fun itemDone(item: String) = """{"type":"response.output_item.done","item":$item}"""

        fun functionCall(arguments: String, id: String = "call_1") =
            """{"type":"function_call","id":"fc_1","call_id":"$id","name":"read_page","arguments":"$arguments"}"""

        fun delta(text: String): String =
            Contracts.json.writeValueAsString(mapOf("type" to "response.output_text.delta", "delta" to text))
    }
}
