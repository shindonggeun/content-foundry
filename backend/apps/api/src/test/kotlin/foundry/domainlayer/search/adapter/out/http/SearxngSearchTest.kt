package foundry.domainlayer.search.adapter.out.http

import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.support.FakePushServer
import foundry.support.FakeWeb
import foundry.support.answer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.net.URI
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** P2-30. SearXNG 의 응답이 어떤 결과가 되는지. 필드 이름은 실제 응답으로 확인하기 전의 추정이다. */
@ExtendWith(OutputCaptureExtension::class)
class SearxngSearchTest {
    private val server = FakePushServer()
    private val search = SearxngSearch(URI(server.origin))

    @AfterEach
    fun stop() = server.close()

    @Test
    fun `query is posted as a json search`() {
        replyJson("""{"results":[]}""")
        search("한글 & 기호=1")
        val request = server.received.single()
        assertEquals("/search", request.path)
        assertEquals(
            "q=%ED%95%9C%EA%B8%80+%26+%EA%B8%B0%ED%98%B8%3D1&format=json&pageno=1&safesearch=1", request.body.decodeToString(),
        )
        assertEquals("application/x-www-form-urlencoded", request.header("Content-Type"))
        assertEquals("page-reader/1.0", request.header("User-Agent"))
        assertNull(request.header("Upgrade"))
        assertEquals(SearchProvider.SEARXNG, search.provider)
    }

    /** `!!` 는 SearXNG 가 검색어를 밖으로 넘기게 하고, 나머지는 엔진과 제한 시간을 바꾼다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "!!g 검색어|g 검색어", "!wp :ko <3 검색어|wp ko 3 검색어", "!! 검색어|검색어", ":!<!x|x", "'  앞\t뒤\u3000 끝  '|앞 뒤 끝",
            "느낌표! a:b 1<2|느낌표! a:b 1<2", "'\u0007!\u0000!g\u001c!x'|g!x",
        ],
    )
    fun `search syntax is taken out of the query`(raw: String, sent: String) =
        assertEquals(sent, SearchQuery.parse(raw)?.value)

    @Test
    fun `empty and long queries are refused`() {
        listOf("", " \n", "!! : <", "\ud800", "가".repeat(201)).forEach { assertNull(SearchQuery.parse(it), it.take(5)) }
        assertEquals(200, SearchQuery.parse("가".repeat(200))?.value?.length)
        assertEquals("가".repeat(200), SearchQuery.parse("\u1100\u1161".repeat(200))?.value, "풀어 쓴 한글")
        assertNull(SearchQuery.parse("가" + " ".repeat(2_000)), "정리하기 전에 거절한다")
        assertEquals("\ud83d\ude00".repeat(200), SearchQuery.parse("\ud83d\ude00".repeat(200))?.value)
    }

    @Test
    fun `results are cleaned and limited`() {
        val usable = (1..9).joinToString(",") { """{"url":"https://a$it.example.test/#x","title":"제목 $it"}""" }
        replyJson(
            """
            {"answers":["지어낸 답"],"results":[
                {"url":"https://a1.example.test/","title":" 줄\n바꿈\u0000 ","content":"${"가".repeat(400)}","engine":"${"e".repeat(80)}"},
                {"url":"http://127.0.0.1/admin","title":"내부","content":""},
                {"url":"javascript:alert(1)","title":"스크립트"},
                {"title":"주소 없음"}, "글", null, {"url":7}, {"url":"https://b.example.test/x"},
                $usable
            ],"unresponsive_engines":[["google","access denied"],["bing"],"글",[1,2]]}
            """,
        )
        val found = search("검색어") as SearchOutcome.Found
        assertEquals(8, found.results.size)
        val (first, second) = found.results
        assertEquals(
            listOf("https://a1.example.test/", "줄 바꿈", "가".repeat(300), "e".repeat(64)),
            first.run { listOf(url.value, title, snippet, engine) },
        )
        assertEquals(listOf("https://b.example.test/x", "", "", null), second.run { listOf(url.value, title, snippet, engine) })
        // 첫 결과와 같은 주소는 한 번만 나온다
        assertEquals((2..7).map { "https://a$it.example.test/" }, found.results.drop(2).map { it.url.value })
        assertEquals(listOf("google" to "access denied", "bing" to "", "" to "", "" to ""), found.unresponsive.map { it.engine to it.message })
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """200|{"results":[]}|OK 0""",
            """200|{"results":[],"unresponsive_engines":[]}|OK 0""",
            """200|{"results":[],"unresponsive_engines":[["google","CAPTCHA"]]}|ENGINES_FAILED google""",
            """200|{"results":[{"url":"http://10.0.0.1/"}],"unresponsive_engines":[["google","CAPTCHA"]]}|ENGINES_FAILED google""",
            """200|{"results":[{"url":"https://example.test/"}],"unresponsive_engines":[["google","CAPTCHA"]]}|OK 1 google""",
            """200|{"results":{}}|SEARCH_UNAVAILABLE""",
            """200|{"results":[|SEARCH_UNAVAILABLE""",
            """200|{}|SEARCH_UNAVAILABLE""",
            """200|[]|SEARCH_UNAVAILABLE""",
            """200|''|SEARCH_UNAVAILABLE""",
            """200|<html>|SEARCH_UNAVAILABLE""",
            """204|''|SEARCH_UNAVAILABLE 204""",
            """400|no query|SEARCH_REJECTED 400""",
            """403|forbidden|SEARCH_REJECTED 403""",
            """429|too many|SEARCH_REJECTED 429""",
            """500|error|SEARCH_UNAVAILABLE 500""",
            """503|{"results":[]}|SEARCH_UNAVAILABLE 503""",
        ],
    )
    fun `each answer has one meaning`(status: Int, body: String, expected: String) {
        server.answer = { it.answer(status, body) }
        assertEquals(expected, search("검색어").text())
        assertEquals(1, server.received.size, "다시 부르지 않는다")
    }

    @ParameterizedTest
    @ValueSource(ints = [301, 302, 303, 307, 308])
    fun `redirect is not followed`(status: Int) = FakePushServer().use { elsewhere ->
        server.answer = { it.answer(status, headers = arrayOf("Location" to "${elsewhere.origin}/?q=x")) }
        assertEquals("SEARCH_REJECTED $status", search("검색어").text())
        assertEquals(0, elsewhere.received.size)
        assertEquals(1, server.received.size)
    }

    @Test
    fun `huge answer is dropped`() {
        replyJson("""{"results":[],"padding":"${"x".repeat(1024 * 1024)}"}""")
        assertEquals("SEARCH_UNAVAILABLE", search("검색어").text())
    }

    @Test
    fun `silent server ends within the limit`() {
        val release = CountDownLatch(1)
        val short = SearxngSearch(URI(server.origin), Duration.ofMillis(500))
        val query = SearchQuery.parse("검색어")!!
        try {
            server.answer = { release.await() }
            assertTimeoutPreemptively(Duration.ofSeconds(4)) { assertEquals("SEARCH_UNAVAILABLE", short.search(query).text()) }
            server.answer = {
                it.sendResponseHeaders(200, 0)
                it.responseBody.write("{".toByteArray())
                it.responseBody.flush()
                release.await()
            }
            assertTimeoutPreemptively(Duration.ofSeconds(4)) { assertEquals("SEARCH_UNAVAILABLE", short.search(query).text()) }

            Thread.currentThread().interrupt()
            assertEquals("SEARCH_UNAVAILABLE", search.search(query).text())
            assertTrue(Thread.interrupted(), "표시를 남긴다")
        } finally {
            release.countDown()
        }
        server.close()
        assertEquals("SEARCH_UNAVAILABLE", search.search(query).text(), "연결할 수 없음")
    }

    /** 원문 읽기와 달리 HttpClient 가 받는다. 데이터가 끊기지 않아도 제한 시간에 연결까지 끊는지 본다. */
    @ParameterizedTest
    @ValueSource(strings = ["1\r\n \r\n", "1;확장\r\n \r\n"])
    fun `server that never pauses is cut off at the limit`(chunk: String) = FakeWeb().use { web ->
        val part = chunk.replace("확장", "x".repeat(1000))
        web.answer = { _, out ->
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
            val parts = part.repeat(100).toByteArray()
            while (true) out.write(parts)
        }
        val search = SearxngSearch(URI("http://127.0.0.1:${web.port}"), Duration.ofMillis(500))
        val outcome = assertTimeoutPreemptively(Duration.ofSeconds(4)) { search.search(SearchQuery.parse("검색어")!!) }
        assertEquals("SEARCH_UNAVAILABLE", outcome.text())
        assertTrue(web.awaitClosed(), "서버의 쓰기가 실패한다")
    }

    @Test
    fun `query stays out of the log`(output: CapturedOutput) {
        server.answer = { it.answer(403, "canary-body") }
        search("canary-query")
        server.close()
        search("canary-query")
        assertTrue("HTTP 403" in output && "cause=ConnectException" in output, output.all)
        assertFalse("canary" in output, output.all)
    }

    private fun search(query: String) = search.search(SearchQuery.parse(query)!!)

    private fun replyJson(body: String) {
        server.answer = { it.answer(200, body, "Content-Type" to "application/json") }
    }

    private fun SearchOutcome.text(): String {
        val head = when (this) {
            is SearchOutcome.Found -> listOf("OK", results.size)
            is SearchOutcome.Failed -> listOfNotNull(reason, httpStatus)
        }
        return (head + unresponsive.map { it.engine }).joinToString(" ")
    }
}
