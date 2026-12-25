package foundry.spike.chatgptplan

import com.sun.net.httpserver.HttpExchange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch

class PlanApiTest : SpikeTest() {
    @Test
    fun `models lists only visible ones`() {
        connect()
        assertEquals(0, run("models"))
        assertEquals("plan-model  Plan Model\nother-model  Other Model\n모델 2개\n", output)
    }

    @Test
    fun `sse text survives chunk boundaries inside a character`() {
        val events = mutableListOf<String>()
        val reader = SseReader(events::add)
        ": comment\r\nevent: x\r\ndata: 가나\r\ndata: 다\r\n\r\ndata: 끝나지 않음\n".toByteArray().forEach { reader.feed(byteArrayOf(it)) }
        assertEquals(listOf("가나\n다"), events)
    }

    @Test
    fun `completed stream returns the joined text`() {
        val answer = respond { it.events(FakeOpenAi.delta("안녕"), FakeOpenAi.delta("하세요"), FakeOpenAi.COMPLETED) }
        assertEquals(Ending.COMPLETED, answer.ending)
        assertEquals("안녕하세요", answer.text)
    }

    @Test
    fun `text after completion is ignored even if the stream stays open`() {
        val release = CountDownLatch(1)
        val answer = respond {
            it.sendEvents(FakeOpenAi.delta("끝"), FakeOpenAi.COMPLETED, FakeOpenAi.delta("뒤"))
            release.await()
        }
        release.countDown()
        assertEquals(Ending.COMPLETED, answer.ending)
        assertEquals("끝", answer.text)
    }

    @Test
    fun `failed and error events carry only the code`() {
        val failed = respond { it.events("""{"type":"response.failed","response":{"error":{"code":"server_error","message":"canary"}}}""") }
        assertEquals(Ending.FAILED, failed.ending)
        assertEquals("server_error", failed.error.toString())

        val error = respond { it.events("""{"type":"error","code":"rate_limit_exceeded","message":"canary","param":null}""") }
        assertEquals(Ending.FAILED, error.ending)
        assertEquals("rate_limit_exceeded", error.error.toString())
    }

    @Test
    fun `incomplete stream is not a success`() {
        val answer = respond {
            it.events(FakeOpenAi.delta("앞부분"), """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}""")
        }
        assertEquals(Ending.INCOMPLETE, answer.ending)
        assertEquals("max_output_tokens", answer.reason)
    }

    @Test
    fun `stream that ends without completion is cut off`() {
        assertEquals(Ending.CUT_OFF, respond { it.events(FakeOpenAi.delta("앞부분")) }.ending)
    }

    @Test
    fun `stalled stream is lost and not sent again`() {
        val release = CountDownLatch(1)
        val answer = respond(streamIdle = Duration.ofMillis(300)) {
            it.sendEvents(FakeOpenAi.delta("앞부분"))
            release.await()
        }
        release.countDown()
        assertEquals(Ending.LOST, answer.ending)
        assertEquals("timeout", answer.reason)
        assertEquals(1, server.responseRequests.size)
    }

    @Test
    fun `dropped connection is lost and not sent again`() {
        val answer = respond { it.sendEvents(FakeOpenAi.delta("앞부분"), length = 10_000) }
        assertEquals(Ending.LOST, answer.ending)
        assertEquals("connection_lost", answer.reason)
        assertEquals(1, server.responseRequests.size)
    }

    @Test
    fun `rejection keeps the code and drops free text`() {
        val rejected = respond { it.reply(400, """{"error":{"code":"unsupported_parameter","param":"text.format","message":"canary"}}""") }
        assertEquals(Ending.REJECTED, rejected.ending)
        assertEquals(400, rejected.status)
        assertEquals("unsupported_parameter param=text.format", rejected.error.toString())

        listOf("""{"detail":"Not allowed for user canary"}""", """{"error":{"code":"oaiapp_canary"}}""",
            """{"error":{"code":"user-canary123"}}""", """{"error":"ab12cd34-0000-4000-8000-00000000abcd"}""", "<html>canary</html>").forEach { body ->
            assertEquals("code 없음", respond { it.reply(403, body) }.error.toString())
        }
    }

    @Test
    fun `redirect is not followed with the bearer token`() {
        val answer = respond {
            it.responseHeaders.add("Location", "/v1/models")
            it.sendResponseHeaders(307, -1)
        }
        assertEquals(307, answer.status)
        assertEquals(0, server.modelRequests.get())
    }

    @ParameterizedTest
    @EnumSource(Probe::class)
    fun `requests use only allowed fields`(probe: Probe) {
        val body = probe.request("plan-model")
        val allowed = setOf("model", "store", "stream", "instructions", "input", "text", "tools")
        assertTrue(allowed.containsAll(body.propertyNames()), body.toString())
        assertFalse(body.get("store").booleanValue())
        assertTrue(body.get("stream").booleanValue())
        assertTrue(body.get("input").isArray)
        assertEquals(probe == Probe.JSON_SCHEMA, body.has("text"))
        assertEquals(probe in setOf(Probe.WEB_SEARCH, Probe.FUNCTION_CALL), body.has("tools"))
        assertEquals(probe == Probe.IMAGE, "data:image/png;base64," in body.toString())
    }

    @Test
    fun `secrets do not leak through toString`() {
        val tokens = Tokens("access-canary", "refresh-canary", Instant.now(), true)
        assertFalse("$tokens ${Credentials("host", FakeOpenAi.CLIENT_ID, tokens)}".contains("canary"))
        assertNull(LostResponse("timeout").cause)
    }

    private fun respond(streamIdle: Duration = Duration.ofSeconds(10), handler: (HttpExchange) -> Unit): Answer {
        if (store.read() == null) connect()
        server.respond = { exchange, _ -> handler(exchange) }
        return api(streamIdle).respond(accessToken(), Probe.STREAM.request("plan-model"))
    }
}
