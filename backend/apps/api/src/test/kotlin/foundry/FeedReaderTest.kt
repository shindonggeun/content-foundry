package foundry

import foundry.adapter.discovery.FeedReader
import foundry.application.discovery.FeedOutcome
import foundry.domainlayer.search.adapter.out.http.WebGet
import foundry.support.FakeWeb
import foundry.support.TestTls
import foundry.support.drip
import foundry.support.reply
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** P2-22. 이름은 테스트가 풀고 접속만 127.0.0.1 의 가짜 서버로 돌린다. 접속과 응답의 나머지 규칙은 `PageFetcherTest` 가 본다. */
@ExtendWith(OutputCaptureExtension::class)
class FeedReaderTest {
    private val web = FakeWeb(tls.server)
    private val names = mutableMapOf(HOST to listOf("93.184.216.34"), "other.example.test" to listOf("93.184.216.35"))
    private val dialed = CopyOnWriteArrayList<String>()

    @AfterEach
    fun stop() = web.close()

    @ParameterizedTest
    @ValueSource(strings = ["application/rss+xml", "text/xml; charset=utf-8", "text/html"])
    fun `registered feed is read whatever type it claims`(type: String) {
        web.answer = { _, out -> out.reply(FEED, type) }
        assertEquals("왜 바닷물은 짤까", read())
        val request = web.requests.single().lines()
        assertEquals(listOf("GET /rss?a=1 HTTP/1.1", "Host: $HOST"), request.take(2))
        assertTrue(request.any { it.startsWith("Accept: application/rss+xml, application/atom+xml") })
    }

    @ParameterizedTest
    @ValueSource(strings = ["10.0.0.5", "127.0.0.1", "169.254.169.254", "93.184.216.34,192.168.0.1"])
    fun `name that points inside is never connected`(addresses: String) {
        names[HOST] = addresses.split(',')
        assertEquals("FEED_BLOCKED_ADDRESS", read())
        assertEquals(0, dialed.size)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "https://other.example.test/rss", "//other.example.test/rss", "http://$HOST/rss", "https://$HOST:8443/rss",
            "https://10.0.0.5/rss",
        ],
    )
    fun `redirect off the registered host is not followed`(location: String) {
        web.answer = { _, out -> out.reply(FEED, status = 301, headers = arrayOf("Location: $location")) }
        assertEquals("FEED_BLOCKED_ADDRESS", read())
        assertEquals(listOf("93.184.216.34"), dialed)
        assertEquals(1, web.requests.size)
    }

    @Test
    fun `redirect on the same host is followed and checked again`() {
        web.answer = { request, out ->
            if ("/rss?" in request) out.reply("", status = 301, headers = arrayOf("Location: /feed.xml")) else out.reply(FEED)
        }
        assertEquals("왜 바닷물은 짤까", read())

        val answers = ArrayDeque(listOf("93.184.216.34", "10.0.0.5"))
        assertEquals("FEED_BLOCKED_ADDRESS", read(resolve = { listOf(answers.removeFirst()) }))
        assertEquals(3, dialed.size, "다시 푼 이름이 내부 주소면 접속하지 않는다")
    }

    @ParameterizedTest
    @CsvSource("404, FEED_HTTP_STATUS", "304, FEED_HTTP_STATUS", "200, FEED_UNSUPPORTED")
    fun `answer that is not a feed is a failure`(status: Int, code: String) {
        web.answer = { _, out -> out.reply("<html><body/></html>", "application/rss+xml", status) }
        assertEquals(code, read())
    }

    @Test
    fun `oversized feed is dropped`() {
        web.answer = { _, out -> out.reply(FEED + " ".repeat(2 * 1024 * 1024)) }
        assertEquals("FEED_TOO_LARGE", read())
    }

    @Test
    fun `slow feed ends in time`() {
        web.answer = { _, out -> out.apply { write("HTTP/1.1 200 OK\r\n\r\n".toByteArray()) }.drip(' ') }
        assertEquals("FEED_TIMEOUT", read(limit = Duration.ofMillis(500)))
    }

    /** 종료할 때 끊긴 읽기를 출처의 실패로 저장하지 않도록 [foundry.application.discovery.DiscoveryHandler] 가 표시를 본다. */
    @Test
    fun `interrupted read returns at once and keeps the mark`() {
        val arrived = CountDownLatch(1)
        web.answer = { _, out ->
            arrived.countDown()
            out.apply { write("HTTP/1.1 200 OK\r\n\r\n".toByteArray()) }.drip(' ')
        }
        val marks = CopyOnWriteArrayList<Boolean>()
        val reader = Thread.ofVirtual().start {
            read()
            marks += Thread.currentThread().isInterrupted
        }
        arrived.await()
        reader.interrupt()
        assertTrue(reader.join(Duration.ofSeconds(3)))
        assertEquals(listOf(true), marks)
    }

    @Test
    fun `address and text stay out of the log`(output: CapturedOutput) {
        web.answer = { _, out -> out.write("canary\r\n\r\n".toByteArray()) }
        assertEquals("FEED_UNREACHABLE", read())
        assertTrue("cause=ProtocolException" in output, output.all)
        assertFalse("canary" in output || HOST in output, output.all)
    }

    /** 첫 항목의 제목이나 실패 코드. */
    private fun read(
        limit: Duration = Duration.ofSeconds(20),
        resolve: (String) -> List<String> = names::getValue,
    ): String {
        val connect = WebGet(
            resolve = { host -> resolve(host).map(InetAddress::getByName) },
            dial = { address, _ ->
                dialed += address.hostAddress
                InetSocketAddress("127.0.0.1", web.port)
            },
            tls = tls.client,
            limit = limit,
        )
        return when (val outcome = FeedReader(connect).read("https://$HOST/rss?a=1")) {
            is FeedOutcome.Read -> outcome.items.first().title
            is FeedOutcome.Failed -> outcome.code
        }
    }

    private companion object {
        const val HOST = "news.example.test"
        const val FEED = "<rss><channel><item><title>왜 바닷물은 짤까</title></item></channel></rss>"
        val tls by lazy { TestTls(HOST) }
    }
}
