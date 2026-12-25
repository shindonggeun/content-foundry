package foundry.spike.chatgptplan

import com.sun.net.httpserver.HttpExchange
import foundry.spike.chatgptplan.Verdict.FAILURE
import foundry.spike.chatgptplan.Verdict.SUCCESS
import foundry.spike.chatgptplan.Verdict.UNKNOWN
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import java.text.Normalizer

class ProbeTest : SpikeTest() {
    private val script = """{"title":"제목","scenes":[{"order":1,"narration":"canary","seconds":4.5}]}"""
    private val searchCall = """{"type":"response.output_item.done","item":{"type":"web_search_call","status":"completed"}}"""

    private val functionCall =
        """{"type":"function_call","id":"fc_1","call_id":"call_1","namespace":"research","name":"searxng_search","arguments":"{\"query\":\"케이블\"}"}"""
    private val reasoning = """{"type":"reasoning","id":"rs_1","summary":[],"encrypted_content":"canary"}"""

    private fun completedWith(vararg items: String) =
        """{"type":"response.completed","response":{"status":"completed","output":[${items.joinToString(",")}]}}"""

    private val JsonNode.answersFunction get() = "function_call_output" in toString()

    @Test
    fun `all probes run once and print a table`() {
        connect()
        server.respond = { exchange, body ->
            when {
                body.has("text") -> exchange.events(FakeOpenAi.delta(script), FakeOpenAi.COMPLETED)
                body.answersFunction -> exchange.events(FakeOpenAi.delta("관리 번호는 NR-7304 입니다."), FakeOpenAi.COMPLETED)
                "namespace" in body.toString() -> exchange.events(completedWith(reasoning, functionCall))
                "input_image" in body.toString() -> exchange.events(FakeOpenAi.delta("yellow, blue, red, green"), FakeOpenAi.COMPLETED)
                body.has("tools") -> exchange.events(searchCall, FakeOpenAi.delta("소식 canary"), FakeOpenAi.COMPLETED)
                "JSON Schema" in body.toString() -> exchange.events(FakeOpenAi.delta("```json\n$script\n```"), FakeOpenAi.COMPLETED)
                "4,000자" in body.toString() -> exchange.events(FakeOpenAi.delta("가".repeat(3_200)), FakeOpenAi.COMPLETED)
                else -> exchange.events(FakeOpenAi.delta(FakeOpenAi.TEXT), FakeOpenAi.COMPLETED)
            }
        }

        assertEquals(0, run("probe"), output)

        assertEquals(8, server.responseRequests.size)
        val rows = output.lines().filter { it.startsWith("|") }
        assertEquals("| 항목 | 결과 | 모델 | 시간 | 글자 수 | 판정 이유 |", rows[0])
        assertEquals(Probe.entries.map { it.id }, rows.drop(2).map { it.split("|")[1].trim() })
        rows.drop(2).forEach { assertTrue(it.contains("| 성공 | `plan-model` | ") && it.contains("초 |"), it) }
        assertTrue(rows.last().endsWith("| 3200 | 한글 3200자, NFC |"), rows.last())
    }

    @Test
    fun `text is shown only on request and without control characters`() {
        connect()
        run("probe", "stream")
        assertFalse(output.contains("canary"))

        checkOutput = false
        server.respond = { exchange, _ -> exchange.events(FakeOpenAi.delta("${FakeOpenAi.TEXT}\u001b[2J"), FakeOpenAi.COMPLETED) }
        run("probe", "stream", "--show-text", "--model", "other-model")
        assertTrue(output.contains("${FakeOpenAi.TEXT}[2J"))
        assertTrue(output.contains("`other-model`"))
        assertEquals("other-model", server.responseRequests.last().text("model"))
    }

    @Test
    fun `schema failure still records the plain json result`() {
        connect()
        server.respond = { exchange, body ->
            if (body.has("text")) {
                exchange.reply(400, """{"error":{"code":"unsupported_parameter","param":"text.format"}}""")
            } else {
                exchange.events(FakeOpenAi.delta(script), FakeOpenAi.COMPLETED)
            }
        }

        assertEquals(0, run("probe", "json-schema"))
        assertTrue(output.contains("| json-schema | 실패 |") && output.contains("HTTP 400 unsupported_parameter param=text.format"), output)
        assertTrue(output.contains("| json-text | 성공 |"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["subscription_sharing_usage_limit_exceeded", "subscription_sharing_user_not_eligible"])
    fun `limit or eligibility error stops the remaining probes`(code: String) {
        connect()
        server.respond = { exchange, _ ->
            if (server.responseRequests.size == 1) {
                exchange.events(FakeOpenAi.delta(FakeOpenAi.TEXT), FakeOpenAi.COMPLETED)
            } else {
                exchange.reply(429, """{"error":{"code":"$code"}}""")
            }
        }

        assertEquals(0, run("probe"))
        assertEquals(2, server.responseRequests.size)
        assertTrue(output.contains("| stream | 성공 |"))
        assertTrue(output.contains("| json-schema | 미확인 |"))
        assertEquals(5, output.lines().count { it.endsWith("| 미확인 | - | - | - | 호출하지 않음: 앞 항목의 $code |") }, output)
    }

    @Test
    fun `limit error inside the stream also stops`() {
        connect()
        server.respond = { exchange, _ ->
            exchange.events("""{"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}}""")
        }
        run("probe")
        assertEquals(1, server.responseRequests.size)
    }

    @Test
    fun `unknown model is refused before inference`() {
        connect()
        listOf("missing", "hidden-model").forEach { assertEquals(1, run("probe", "--model", it)) }
        assertTrue(server.responseRequests.isEmpty())
    }

    @Test
    fun `verdict separates failures from things that could not be checked`() {
        fun rejected(status: Int, code: String) = Answer(Ending.REJECTED, status, ErrorCode(code, null))
        assertEquals(FAILURE, Probe.WEB_SEARCH.verdict(rejected(400, "unsupported_tool")))
        assertEquals(FAILURE, Probe.WEB_SEARCH.verdict(rejected(403, "tool_not_allowed")))
        assertEquals(UNKNOWN, Probe.STREAM.verdict(rejected(401, "invalid_token")))
        assertEquals(UNKNOWN, Probe.STREAM.verdict(rejected(429, "rate_limit_exceeded")))
        assertEquals(UNKNOWN, Probe.STREAM.verdict(rejected(503, "server_error")))
        assertEquals(UNKNOWN, Probe.STREAM.verdict(Answer(Ending.FAILED, 200, ErrorCode("server_error", null))))
        assertEquals(FAILURE, Probe.STREAM.verdict(Answer(Ending.FAILED, 200, ErrorCode("invalid_prompt", null))))
        assertEquals(UNKNOWN, Probe.STREAM.verdict(Answer(Ending.LOST, reason = "timeout")))
        assertEquals(UNKNOWN, Probe.STREAM.verdict(Answer(Ending.CUT_OFF, text = "앞부분")))
        assertEquals(FAILURE, Probe.KOREAN_LONG.verdict(Answer(Ending.INCOMPLETE, reason = "max_output_tokens", text = "가".repeat(4_000))))
        assertEquals(FAILURE, Probe.STREAM.verdict(Answer(Ending.COMPLETED, refused = true)))
        assertEquals(FAILURE, Probe.STREAM.verdict(completed(" ")))
    }

    @Test
    fun `json probes validate the script in the app`() {
        listOf(Probe.JSON_SCHEMA, Probe.JSON_TEXT).forEach { probe ->
            assertEquals(SUCCESS, probe.verdict(completed(script)))
            assertEquals(FAILURE, probe.verdict(completed("""{"title":"제목"}""")))
            assertEquals(FAILURE, probe.verdict(completed("""{"title":"제목","scenes":[]}""")))
            assertEquals(FAILURE, probe.verdict(completed("설명입니다. $script")))
        }
        assertEquals(FAILURE, Probe.JSON_SCHEMA.verdict(completed("```json\n$script\n```")))
        assertEquals(SUCCESS, Probe.JSON_TEXT.verdict(completed("```json\n$script\n```\n")))
        assertEquals(FAILURE, Probe.JSON_TEXT.verdict(completed("결과:\n```json\n$script\n```")))
    }

    @Test
    fun `failed stream leaves the other probes unchecked`() {
        connect()
        server.respond = { exchange, _ -> exchange.reply(400, """{"error":{"code":"model_not_found"}}""") }
        assertEquals(0, run("probe"))
        assertEquals(1, server.responseRequests.size)
        assertTrue(output.contains("| stream | 실패 |"))
        assertEquals(6, output.lines().count { it.endsWith("| 미확인 | - | - | - | 호출하지 않음: stream 이 성공하지 않음 |") }, output)
    }

    @Test
    fun `function result is sent back with the original output items`() {
        connect()
        server.respond = { exchange, body ->
            if (body.answersFunction) {
                exchange.events(FakeOpenAi.delta("NR-7304"), FakeOpenAi.COMPLETED)
            } else {
                val done = listOf(reasoning, functionCall).map { """{"type":"response.output_item.done","item":$it}""" }
                exchange.events(done[0], done[1], FakeOpenAi.COMPLETED)
            }
        }
        assertEquals(0, run("probe", "function-call"))

        assertTrue(output.contains("| function-call | 성공 |"), output)
        val (first, second) = server.responseRequests
        val tool = first.get("tools").single()
        assertEquals("namespace", tool.text("type"))
        assertEquals("function", tool.get("tools").single().text("type"))
        assertEquals(first.get("tools"), second.get("tools"))
        val input = second.get("input").toList()
        assertEquals(first.get("input").toList() + listOf(reasoning, functionCall).map(json::readTree), input.dropLast(1))
        assertEquals("call_1", input.last().text("call_id"))
    }

    @Test
    fun `function probe tells which step did not work`() {
        fun result(first: String, second: (HttpExchange) -> Unit = { error("보내면 안 된다") }): String {
            connect()
            server.respond = { exchange, body -> if (body.answersFunction) second(exchange) else exchange.events(FakeOpenAi.delta(" "), first) }
            run("probe", "function-call")
            return output.lines().last { it.startsWith("| function-call") }
        }
        assertTrue(result(FakeOpenAi.COMPLETED).contains("| 미확인 |"))
        assertTrue(result(completedWith(functionCall.replace("query", "q"))).contains("| 실패 |"))
        result(completedWith(functionCall)) { it.reply(400, """{"error":{"code":"invalid_request"}}""") }.let {
            assertTrue(it.contains("| 실패 |") && it.contains("함수 결과 전달: HTTP 400 invalid_request"), it)
        }
        val bare = completedWith("""{"type":"reasoning","id":"rs_1","summary":[]}""", functionCall)
        result(bare) { it.reply(400, """{"error":{"code":"invalid_request"}}""") }.let {
            assertTrue(it.contains("| 미확인 |") && it.contains("암호화된 내용이 없음"), it)
        }
        assertTrue(result(completedWith(functionCall)) { it.events(FakeOpenAi.delta("모름"), FakeOpenAi.COMPLETED) }.contains("| 미확인 |"))
    }

    @Test
    fun `image probe checks the order of colors`() {
        assertEquals(SUCCESS, Probe.IMAGE.verdict(completed("Yellow, blue, red, green.")))
        assertEquals(FAILURE, Probe.IMAGE.verdict(completed("red, green, blue, yellow")))
        assertEquals(UNKNOWN, Probe.IMAGE.verdict(completed("노랑, 파랑, 빨강, 초록")))
    }

    @Test
    fun `failed web search does not count`() {
        connect()
        server.respond = { exchange, _ ->
            exchange.events(searchCall.replace("completed", "failed"), FakeOpenAi.delta("소식"), FakeOpenAi.COMPLETED)
        }
        run("probe", "web-search")
        assertTrue(output.contains("| web-search | 미확인 |"), output)
    }

    @Test
    fun `web search needs a visible search call`() {
        assertEquals(UNKNOWN, Probe.WEB_SEARCH.verdict(completed("소식")))
        assertEquals(SUCCESS, Probe.WEB_SEARCH.verdict(Answer(Ending.COMPLETED, text = "소식", searchedWeb = true)))
    }

    @Test
    fun `korean probe checks length, broken characters and nfc`() {
        val long = "가나다".repeat(1_000)
        assertEquals(SUCCESS, Probe.KOREAN_LONG.verdict(completed(long)))
        assertEquals(UNKNOWN, Probe.KOREAN_LONG.verdict(completed(long.drop(1))))
        assertEquals(FAILURE, Probe.KOREAN_LONG.verdict(completed("$long\uFFFD")))
        assertEquals(FAILURE, Probe.KOREAN_LONG.verdict(completed(Normalizer.normalize(long, Normalizer.Form.NFD))))
    }

    private fun completed(text: String) = Answer(Ending.COMPLETED, 200, text = text)

    private fun Probe.verdict(answer: Answer) = judge(answer).verdict
}
