package foundry

import foundry.adapter.search.PageFetcher
import foundry.adapter.search.WebGet
import foundry.adapter.search.parsing
import foundry.application.search.PageOutcome
import foundry.application.search.PageProvider
import foundry.application.search.ToolFailure
import foundry.application.search.WebPage
import foundry.application.search.WebUrl
import foundry.support.FakeWeb
import foundry.support.TestTls
import foundry.support.drip
import foundry.support.reply
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLContext

/** P2-26, P2-27. 이름은 공인 주소로 풀고 접속만 127.0.0.1 의 가짜 서버로 돌려, 운영 규칙을 그대로 시험한다. */
@ExtendWith(OutputCaptureExtension::class)
class PageFetcherTest {
    private val web = FakeWeb()
    private val names = mutableMapOf(
        HOST to listOf("93.184.216.34"),
        "other.example.test" to listOf("93.184.216.35"),
        "inner.example.test" to listOf("10.0.0.5"),
    )
    private val resolved = CopyOnWriteArrayList<String>()
    private val dialed = CopyOnWriteArrayList<InetAddress>()

    @AfterEach
    fun stop() = web.close()

    @Test
    fun `page is read with a fixed request`() {
        web.answer = { _, out -> out.reply("<title>제목</title><article><p>첫 문단</p>둘째</article>", "text/html; charset=UTF-8") }
        val page = page("http://$HOST/위키?q=1#part")
        assertEquals("http://$HOST/%EC%9C%84%ED%82%A4?q=1", page.finalUrl.value)
        assertEquals(listOf("text/html", "제목", "첫 문단\n둘째"), listOf(page.mediaType, page.title, page.text))
        assertFalse(page.truncated)
        val expected = """
            GET /%EC%9C%84%ED%82%A4?q=1 HTTP/1.1
            Host: $HOST
            User-Agent: page-reader/1.0
            Accept: text/html, application/xhtml+xml, text/plain;q=0.8
            Accept-Encoding: gzip
            Connection: close
        """.trimIndent().replace("\n", "\r\n")
        assertEquals(listOf(expected), web.requests)
        assertEquals(PageProvider.HTTP, fetcher().provider)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "10.0.0.5", "127.0.0.1", "169.254.169.254", "::ffff:10.0.0.5",
            // 공인 주소가 섞여 있어도 막는다
            "93.184.216.34,10.0.0.5", "10.0.0.5,93.184.216.34", "2606:4700::1111,10.0.0.5",
        ],
    )
    fun `name that points inside is never connected`(addresses: String) {
        names[HOST] = addresses.split(',')
        assertEquals("BLOCKED_ADDRESS", read())
        assertEquals(0, dialed.size)
        assertEquals(0, web.requests.size)
    }

    /** 통신사가 준 IPv6 를 가진 내부 기기는 주소만으로 가려낼 수 없다. */
    @ParameterizedTest
    @ValueSource(strings = ["2606:4700::1111", "::1", "fd00::1,fe80::1"])
    fun `ipv6 is never connected`(addresses: String) {
        names[HOST] = addresses.split(',')
        assertEquals("UNREACHABLE", read())
        assertEquals(0, dialed.size)
    }

    /** 이름을 다시 풀면 둘째 답이 내부 주소일 수 있다. */
    @Test
    fun `checked address itself is dialed`() {
        val public = InetAddress.getByName("93.184.216.34")
        val answers = ArrayDeque(listOf(listOf(public), listOf(InetAddress.getByName("127.0.0.1"))))
        web.answer = { _, out -> out.reply("", status = 302, headers = arrayOf("Location: /again")) }
        val outcome = fetcher(resolve = { answers.removeFirst() }).read(url("http://$HOST/"))
        assertSame(public, dialed.single())
        assertEquals("BLOCKED_ADDRESS", outcome.text(), "옮겨 갈 때는 다시 풀고 다시 검사한다")
        assertEquals(0, answers.size)
        assertEquals(1, web.requests.size)
    }

    @Test
    fun `two ipv4 addresses are tried at most`() {
        val refused = ServerSocket(0).use { InetSocketAddress(InetAddress.getLoopbackAddress(), it.localPort) }
        names[HOST] = listOf("2606:4700::1111", "93.184.216.34", "93.184.216.36", "93.184.216.37")
        assertEquals("UNREACHABLE", fetcher(dial = { refused }).read(url("http://$HOST/")).text())
        assertEquals(listOf("93.184.216.34", "93.184.216.36"), dialed.map { it.hostAddress })

        dialed.clear()
        val second = fetcher(dial = { if (dialed.size == 1) refused else InetSocketAddress("127.0.0.1", web.port) })
        assertEquals("본문", second.read(url("http://$HOST/")).text())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "http://inner.example.test/", "//inner.example.test/", "http://127.0.0.1/", "http://127.1/", "http://2130706433/",
            "http://[::1]/", "http://localhost/", "http://$HOST:8080/", "http://user@$HOST/", "ftp://$HOST/", "file:///etc/passwd",
            "/a b",
        ],
    )
    fun `redirect that leaves the rules is not followed`(location: String) {
        web.answer = { _, out -> out.reply("", status = 302, headers = arrayOf("Location: $location")) }
        assertEquals("BLOCKED_ADDRESS", read())
        assertEquals(1, web.requests.size)
        assertEquals(1, dialed.size)
    }

    @ParameterizedTest
    @ValueSource(ints = [301, 302, 303, 307, 308])
    fun `three redirects are followed and the fourth is not`(status: Int) {
        var left = 3
        web.answer = { _, out ->
            if (left-- > 0) out.reply("", status = status, headers = arrayOf("Location: http://other.example.test/한글/$left"))
            else out.reply("끝")
        }
        val page = page("http://$HOST/a")
        assertEquals("끝", page.text)
        assertEquals("http://other.example.test/%ED%95%9C%EA%B8%80/0", page.finalUrl.value)
        assertEquals(listOf(HOST, "other.example.test", "other.example.test", "other.example.test"), resolved)
        assertEquals("Host: other.example.test", web.requests.last().lines()[1])

        left = 4
        web.requests.clear()
        assertEquals("TOO_MANY_REDIRECTS", read())
        assertEquals(4, web.requests.size)
    }

    @ParameterizedTest
    @ValueSource(ints = [101, 201, 204, 206, 300, 302, 304, 401, 403, 404, 429, 500, 503, 999])
    fun `only 200 is a page`(status: Int) {
        web.answer = { _, out -> out.reply("본문", status = status) }
        assertEquals("HTTP_STATUS $status", read())
        assertEquals(1, web.requests.size)
    }

    @ParameterizedTest
    @MethodSource("framings")
    fun `body framing is understood`(name: String, response: ByteArray) {
        web.answer = { _, out -> out.write(response) }
        assertEquals("hello world", read(), name)
    }

    @ParameterizedTest
    @MethodSource("malformed")
    fun `response that does not add up is dropped`(name: String, response: ByteArray) {
        web.answer = { _, out -> out.write(response) }
        assertEquals("UNREACHABLE", read(), name)
    }

    @ParameterizedTest
    @MethodSource("oversized")
    fun `oversized response is dropped without reading it all`(name: String, send: (OutputStream) -> Unit) {
        web.answer = { _, out -> send(out) }
        assertEquals("TOO_LARGE", read(), name)
        assertTrue(web.awaitClosed(), name)
    }

    @Test
    fun `largest page is kept up to the stored length`() {
        web.answer = { _, out -> out.reply("a".repeat(MAX_BYTES)) }
        val page = page()
        assertEquals("a".repeat(100_000), page.text)
        assertTrue(page.truncated)
    }

    @ParameterizedTest
    @CsvSource(
        "application/pdf", "image/png", "application/json", "application/octet-stream", "text/html-x", "''",
        "text/html; charset=shift_jis", "text/plain; charset=utf-16",
    )
    fun `other formats are refused`(type: String) {
        web.answer = { _, out -> out.reply("본문", type) }
        assertEquals("UNSUPPORTED_TYPE", read())
    }

    @Test
    fun `missing or repeated type and unknown compression are refused`() {
        listOf(
            "Content-Length: 1", "Content-Type: text/plain\r\nContent-Type: text/html\r\nContent-Length: 1",
            "Content-Type: text/plain\r\nContent-Encoding: br\r\nContent-Length: 1",
            "Content-Type: text/plain\r\nContent-Encoding: gzip, gzip\r\nContent-Length: 1",
        ).forEach { headers ->
            web.answer = { _, out -> out.write("HTTP/1.1 200 OK\r\n$headers\r\n\r\na".toByteArray()) }
            assertEquals("UNSUPPORTED_TYPE", read(), headers)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "text/plain; charset=EUC-KR, x-windows-949, ''",
        "'text/html;charset=\"ks_c_5601-1987\"', x-windows-949, ''",
        "text/html, x-windows-949, <meta charset=euc-kr>",
        "text/html, x-windows-949, '<META http-equiv=\"Content-Type\" content=\"text/html; charset=euc-kr\">'",
        "text/html; charset=utf-8, UTF-8, <meta charset=euc-kr>",
        "text/html, UTF-8, ''",
        "application/xhtml+xml, UTF-8, '\uFEFF<title>제목</title>'",
    )
    fun `charset comes from the header, then the document`(type: String, charset: String, head: String) {
        val body = "${head}똠방각하 펲시콜라".toByteArray(Charset.forName(charset))
        web.answer = { _, out ->
            out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray() + body)
        }
        val page = page()
        assertEquals("똠방각하 펲시콜라", page.text)
        if ("title" in head) assertEquals("제목", page.title)
    }

    @Test
    fun `page without text is not a source`() {
        web.answer = { _, out -> out.reply("<div id=root></div><script>render()</script>", "text/html") }
        assertEquals("NO_TEXT", read())
        web.answer = { _, out -> out.reply(" \r\n\t\u0000\u00a0") }
        assertEquals("NO_TEXT", read())
    }

    /** 크기는 한도 안이지만 요소가 너무 많다. 첫째는 태그 몇 개가 요소를 몇 배로 늘린다. */
    @ParameterizedTest
    @ValueSource(strings = ["<p><b><i>", "<div>", "<br>"])
    fun `document that grows while parsing is dropped`(tags: String) {
        web.answer = { _, out -> out.reply(tags.repeat(200_000), "text/html") }
        assertEquals("TOO_LARGE", read())
    }

    /** NFC 는 이어진 결합 문자를 정렬하는 데 제곱 시간을 쓴다. 자르지 않으면 이 2 MiB 가 CPU 를 몇 분 동안 잡는다. */
    @Test
    fun `run of combining marks is cut before it costs`() {
        val marks = "a" + "\u0315".repeat(MAX_BYTES / 4 - 1) + "\u0316".repeat(MAX_BYTES / 4 - 1)
        val packed = gzip(marks.toByteArray())
        web.answer = { _, out ->
            out.write("${OK}Content-Encoding: gzip\r\nContent-Length: ${packed.size}\r\n\r\n".toByteArray() + packed)
        }
        val text = assertTimeoutPreemptively(Duration.ofSeconds(3)) { read() }
        assertEquals("a" + "\u0315".repeat(30), text)
    }

    /** 데이터가 끊기지 않으면 가상 스레드의 읽기는 interrupt 를 보지 않는다. TLS 가 스스로 버리는 레코드라 받은 크기로도 막지 못한다. */
    @Test
    fun `server that never pauses is cut off at the limit`() {
        // user_canceled 경고
        val warnings = byteArrayOf(21, 3, 3, 0, 2, 1, 90).let { record -> ByteArray(70_000) { record[it % record.size] } }
        web.serve = { while (true) it.outputStream.write(warnings) }
        val outcome = assertTimeoutPreemptively(Duration.ofSeconds(4)) { fetcher(limit = SHORT).read(url("https://$HOST/")) }
        assertEquals("TIMEOUT", outcome.text())
        assertTrue(web.awaitClosed(), "서버의 쓰기가 실패한다")
    }

    /** 한 바이트씩 계속 오면 읽기마다 거는 제한으로는 끝나지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = ["DNS", "TLS", "TLS 조각", "응답 없음", "헤더 조각", "1xx 반복", "본문 조각", "chunk 조각"])
    fun `whole read ends within the limit`(stage: String) {
        val release = CountDownLatch(1)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n"
        web.answer = { _, out ->
            when (stage) {
                "응답 없음" -> release.await()
                "헤더 조각" -> out.apply { write("HTTP/1.1 200 OK\r\nX: ".toByteArray()) }.drip('a')
                "1xx 반복" -> while (true) out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()).also { Thread.sleep(20) }
                "본문 조각" -> out.apply { write("$head\r\n".toByteArray()) }.drip('a')
                "chunk 조각" -> out.apply { write("${head}Transfer-Encoding: chunked\r\n\r\n5;".toByteArray()) }.drip('a')
            }
        }
        if (stage == "TLS") web.serve = { release.await() }
        // 16 KiB 짜리 handshake 레코드를 한 바이트씩 보낸다
        if (stage == "TLS 조각") web.serve = { it.outputStream.apply { write(byteArrayOf(22, 3, 3, 64, 0)) }.drip('a') }
        val scheme = if (stage.startsWith("TLS")) "https" else "http"
        val fetcher = if (stage == "DNS") {
            fetcher(limit = SHORT, resolve = { release.await(); emptyList() })
        } else {
            fetcher(limit = SHORT)
        }
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(4)) {
                assertEquals("TIMEOUT", fetcher.read(url("$scheme://$HOST/")).text())
            }
            if (stage !in setOf("DNS", "TLS", "응답 없음")) assertTrue(web.awaitClosed(), "연결도 끊는다")
        } finally {
            release.countDown()
        }
    }

    /** 해석은 둘까지만 함께 돌고, 자리를 기다리는 시간도 전체 제한에 든다. */
    @Test
    fun `parsing waits for a place within the limit`() {
        val (busy, release) = CountDownLatch(2) to CountDownLatch(1)
        val virtual = CopyOnWriteArrayList<Boolean>()
        val holders = List(2) {
            Thread.ofVirtual().start {
                parsing {
                    virtual += Thread.currentThread().isVirtual
                    busy.countDown()
                    release.await()
                }
            }
        }
        try {
            assertTrue(busy.await(5, SECONDS))
            assertEquals("TIMEOUT", fetcher(limit = SHORT).read(url("http://$HOST/")).text())
        } finally {
            release.countDown()
        }
        holders.forEach { it.join() }
        assertEquals("본문", read())
        assertEquals(listOf(false, false), virtual)
    }

    /** 답변을 중지하면 도구를 돌리던 스레드를 interrupt 한다. */
    @Test
    fun `interrupted reader returns at once and keeps the mark`() {
        val arrived = CountDownLatch(1)
        web.answer = { _, out ->
            arrived.countDown()
            out.apply { write("HTTP/1.1 200 OK\r\n".toByteArray()) }.drip('a')
        }
        val results = CopyOnWriteArrayList<String>()
        val reader = Thread.ofVirtual().start {
            results += fetcher().read(url("http://$HOST/")).text()
            results += "${Thread.currentThread().isInterrupted}"
        }
        arrived.await()
        reader.interrupt()
        assertTrue(reader.join(Duration.ofSeconds(3)))
        assertEquals(listOf("UNREACHABLE", "true"), results)
        assertTrue(web.awaitClosed(), "연결도 끊는다")
    }

    @Test
    fun `failed lookup and broken code end as one reason`() {
        assertEquals("UNREACHABLE", fetcher(resolve = { throw UnknownHostException(it) }).read(url("http://$HOST/")).text())
        assertEquals("UNREACHABLE", fetcher(resolve = { emptyList() }).read(url("http://$HOST/")).text())
        assertEquals("TOOL_ERROR", fetcher(resolve = { error(it) }).read(url("http://$HOST/")).text())
        assertEquals(0, dialed.size)
    }

    @Test
    fun `tls checks the name of the address`() {
        FakeWeb(tls.server).use { secure ->
            assertEquals("본문", read("https://$HOST/", secure))
            assertEquals(listOf(HOST), secure.serverNames)
            assertEquals("UNREACHABLE", read("https://other.example.test/", secure), "다른 이름의 인증서")
            assertEquals("UNREACHABLE", read("https://$HOST/", secure, SSLContext.getDefault()), "믿지 않는 인증서")
            assertEquals(1, secure.requests.size, "확인하지 못하면 요청을 보내지 않는다")

            secure.answer = { _, out -> out.reply("", status = 301, headers = arrayOf("Location: http://$HOST/")) }
            assertEquals("BLOCKED_ADDRESS", read("https://$HOST/", secure), "평문으로 내려가지 않는다")
            assertEquals(0, web.requests.size)
        }
    }

    @Test
    fun `address and text stay out of the log`(output: CapturedOutput) {
        web.answer = { _, out -> out.write("canary-body\r\n\r\n".toByteArray()) }
        assertEquals("UNREACHABLE", read("http://$HOST/canary-path"))
        assertEquals("TOOL_ERROR", fetcher(resolve = { error("canary-error $it") }).read(url("http://$HOST/")).text())
        assertTrue("cause=ProtocolException" in output && "cause=IllegalStateException" in output, output.all)
        assertFalse("canary" in output || "example.test" in output, output.all)
    }

    private fun fetcher(
        limit: Duration = Duration.ofSeconds(20),
        secure: FakeWeb = web,
        tls: SSLContext = PageFetcherTest.tls.client,
        dial: ((InetAddress) -> InetSocketAddress)? = null,
        resolve: (String) -> List<InetAddress> = { host -> names.getValue(host).map(InetAddress::getByName) },
    ) = PageFetcher(WebGet(
        resolve = { host -> resolved += host; resolve(host) },
        dial = { address, port ->
            dialed += address
            dial?.invoke(address) ?: InetSocketAddress("127.0.0.1", if (port == 443) secure.port else web.port)
        },
        tls = tls,
        limit = limit,
    ))

    private fun read(address: String = "http://$HOST/", secure: FakeWeb = web, tls: SSLContext = PageFetcherTest.tls.client) =
        fetcher(secure = secure, tls = tls).read(url(address)).text()

    private fun page(address: String = "http://$HOST/"): WebPage = when (val outcome = fetcher().read(url(address))) {
        is PageOutcome.Read -> outcome.page
        is PageOutcome.Failed -> error(outcome.text())
    }

    private fun url(address: String) = WebUrl.parse(address)!!

    private fun PageOutcome.text() = when (this) {
        is PageOutcome.Read -> page.text
        is PageOutcome.Failed -> listOfNotNull(reason, httpStatus).joinToString(" ")
    }

    companion object {
        private const val HOST = "good.example.test"
        private const val MAX_BYTES = 2 * 1024 * 1024
        private val SHORT = Duration.ofMillis(500)
        private val tls by lazy { TestTls(HOST) }

        private const val OK = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n"
        private const val CHUNKED = "${OK}Transfer-Encoding: chunked\r\n\r\n"

        private fun gzip(bytes: ByteArray) =
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

        private fun case(name: String, vararg parts: Any) =
            arrayOf<Any>(name, parts.map { if (it is ByteArray) it else "$it".toByteArray() }.reduce(ByteArray::plus))

        @JvmStatic
        fun framings(): List<Array<Any>> {
            val packed = gzip("hello world".toByteArray())
            return listOf(
                case("길이", OK, "Content-Length: 11\r\n\r\nhello world and more"),
                case("연결이 끝날 때까지", OK, "\r\nhello world"),
                case("HTTP/1.0 과 이유 없는 상태", "HTTP/1.0 200\r\ncontent-type:text/plain\r\n\r\nhello world"),
                case("LF 줄 끝", OK.replace("\r", ""), "\nhello world"),
                case("chunk", CHUNKED, "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"),
                case("chunk 확장, 대문자, 앞의 0, 꼬리", CHUNKED, "005;a=\"b\"\r\nhello\r\n6 ; x\r\n world\r\n0;end\r\nX: y\r\n\r\n"),
                case("chunk 이름의 대문자", OK, "Transfer-Encoding: Chunked\r\n\r\nB\r\nhello world\r\n0\r\n\r\n"),
                case("100 뒤의 200", "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 103 Early Hints\r\nLink: x\r\n\r\n", OK, "\r\nhello world"),
                case("gzip", OK, "Content-Encoding: gzip\r\nContent-Length: ${packed.size}\r\n\r\n", packed),
                case(
                    "gzip 과 chunk", OK, "Content-Encoding: x-gzip\r\nTransfer-Encoding: chunked\r\n\r\n",
                    "${packed.size.toString(16)}\r\n", packed, "\r\n0\r\n\r\n",
                ),
                case("identity", OK, "Content-Encoding: identity\r\n\r\nhello world"),
            )
        }

        @JvmStatic
        fun malformed() = listOf(
            case("빈 응답", ""),
            case("HTTP 가 아님", "hello world\r\n\r\n"),
            case("다른 버전", "HTTP/2 200\r\nContent-Type: text/plain\r\n\r\nhello"),
            case("상태가 숫자가 아님", "HTTP/1.1 2x0 OK\r\n\r\n"),
            case("상태가 네 자리", "HTTP/1.1 2000 OK\r\n\r\n"),
            case("빈 줄 없이 끝남", OK),
            case("줄 중간에 끝남", "HTTP/1.1 200 OK\r\nContent-Ty"),
            case("1xx 뒤에 끝남", "HTTP/1.1 100 Continue\r\n\r\n"),
            case("콜론 없는 헤더", OK, "Broken\r\n\r\nhello"),
            case("이름 없는 헤더", OK, ": x\r\n\r\nhello"),
            case("콜론 앞의 공백", OK, "Content-Length : 5\r\n\r\nhello"),
            case("이어지는 줄", OK, "X: a\r\n b\r\n\r\nhello"),
            case("헤더 안의 CR", "HTTP/1.1 302 Found\r\nLocation: http://$HOST/a\rX: y\r\n\r\n"),
            case("헤더 안의 NUL", OK, "X: \u0000\r\n\r\nhello"),
            case("서로 다른 길이 둘", OK, "Content-Length: 5\r\nContent-Length: 6\r\n\r\nhello!"),
            case("같은 길이 둘", OK, "Content-Length: 5\r\nContent-Length: 5\r\n\r\nhello"),
            case("목록으로 적은 길이", OK, "Content-Length: 5, 5\r\n\r\nhello"),
            case("음수 길이", OK, "Content-Length: -5\r\n\r\nhello"),
            case("부호 있는 길이", OK, "Content-Length: +5\r\n\r\nhello"),
            case("빈 길이", OK, "Content-Length: \r\n\r\nhello"),
            case("길이보다 짧은 본문", OK, "Content-Length: 6\r\n\r\nhello"),
            case("길이와 chunk", OK, "Content-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n"),
            case("모르는 전송 방식", OK, "Transfer-Encoding: gzip, chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n"),
            case("전송 방식 둘", OK, "Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n"),
            case("음수 chunk", CHUNKED, "-5\r\nhello\r\n0\r\n\r\n"),
            case("부호 있는 chunk", CHUNKED, "+5\r\nhello\r\n0\r\n\r\n"),
            case("0x 로 적은 chunk", CHUNKED, "0x5\r\nhello\r\n0\r\n\r\n"),
            case("빈 chunk 크기", CHUNKED, "\r\nhello\r\n0\r\n\r\n"),
            case("chunk 크기 앞의 공백", CHUNKED, " 5\r\nhello\r\n0\r\n\r\n"),
            case("chunk 뒤에 줄 끝이 없음", CHUNKED, "5\r\nhelloX\r\n0\r\n\r\n"),
            case("마지막 chunk 가 없음", CHUNKED, "5\r\nhello\r\n"),
            case("chunk 중간에 끝남", CHUNKED, "a\r\nhello"),
            case("gzip 이 아닌 본문", OK, "Content-Encoding: gzip\r\n\r\nhello"),
            case("잘린 gzip", OK, "Content-Encoding: gzip\r\n\r\n", gzip("hello world".toByteArray()).copyOf(20)),
        )

        @JvmStatic
        fun oversized(): List<Array<Any>> {
            fun case(name: String, send: (OutputStream) -> Unit) = arrayOf<Any>(name, send)
            fun forever(head: String, part: String): (OutputStream) -> Unit = { out ->
                out.write(head.toByteArray())
                while (true) out.write(part.toByteArray())
            }
            val zeros = gzip(ByteArray(50 * 1024 * 1024))
            // 상한보다 작게 받은 것이 풀면 50 MiB 다
            check(zeros.size < MAX_BYTES / 10)
            val block = "a".repeat(1024)
            return listOf(
                case("알려 준 길이") { it.write("${OK}Content-Length: ${MAX_BYTES + 1}\r\n\r\n".toByteArray()) },
                case("long 을 넘는 길이") { it.write("${OK}Content-Length: 99999999999999999999\r\n\r\n".toByteArray()) },
                case("int 로 바꾸면 5 인 길이") { it.write("${OK}Content-Length: 4294967301\r\n\r\nhello".toByteArray()) },
                case("끝나지 않는 본문", forever("$OK\r\n", block)),
                case("끝나지 않는 chunk", forever(CHUNKED, "400\r\n$block\r\n")),
                case("큰 chunk") { it.write("${CHUNKED}200001\r\n".toByteArray()) },
                case("int 를 넘는 chunk") { it.write("${CHUNKED}100000005\r\nhello".toByteArray()) },
                case("long 을 넘는 chunk") { it.write("${CHUNKED}10000000000000005\r\nhello".toByteArray()) },
                case("긴 chunk 확장", forever("${CHUNKED}5;", block)),
                case("본문 한 바이트마다 긴 확장", forever(CHUNKED, "1;${"x".repeat(1000)}\r\na\r\n")),
                case("압축 폭탄") {
                    it.write("${OK}Content-Encoding: gzip\r\nContent-Length: ${zeros.size}\r\n\r\n".toByteArray() + zeros)
                },
                case("긴 헤더 줄", forever("${OK}X: ", block)),
                case("끝나지 않는 상태 줄", forever("HTTP/1.1 200 ", block)),
                case("많은 헤더", forever(OK, "X: y\r\n")),
                case("끝나지 않는 1xx", forever("", "HTTP/1.1 100 Continue\r\n\r\n")),
            )
        }
    }
}
