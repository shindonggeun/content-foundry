package foundry.adapter.search

import foundry.application.connection.requireNoTransaction
import foundry.application.kinds
import foundry.application.search.PageOutcome
import foundry.application.search.PagePort
import foundry.application.search.PageProvider
import foundry.application.search.PublicAddresses
import foundry.application.search.ToolFailure
import foundry.application.search.WebPage
import foundry.application.search.WebUrl
import foundry.application.search.cutTo
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.time.Duration
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

private val TOTAL_LIMIT = Duration.ofSeconds(20)
private val CONNECT_LIMIT = Duration.ofSeconds(5)
private const val MAX_CONNECTS = 2
private const val MAX_REDIRECTS = 3
private const val META_BYTES = 1024

private val REDIRECTS = setOf(301, 302, 303, 307, 308)
private const val PLAIN_TEXT = "text/plain"
private val MEDIA_TYPES = setOf("text/html", "application/xhtml+xml", PLAIN_TEXT)

private val CHARSET = Regex("""(?i);\s*charset\s*=\s*["']?([^\s;"']+)""")
private val META_CHARSET = Regex("""(?i)<meta[^>]+charset\s*=\s*["']?\s*([^\s;"'/>]+)""")
private val CHARSETS: Map<String, Charset> = mapOf(
    Charsets.UTF_8 to "utf-8 utf8",
    // EUC-KR 이라고 적은 문서도 대개 이 확장 글자를 쓴다. 브라우저도 이렇게 읽는다
    Charset.forName("x-windows-949") to "euc-kr ks_c_5601-1987 ksc5601 korean windows-949 x-windows-949 cp949 ms949",
    Charset.forName("windows-1252") to "windows-1252 cp1252 iso-8859-1 latin1 us-ascii ascii",
).flatMap { (charset, names) -> names.split(' ').map { it to charset } }.toMap()

/** 운영에서 쓰는 배선. 설정이나 프로필로 바꾸는 길은 없다. */
internal fun pageFetcher() =
    PageFetcher({ InetAddress.getAllByName(it).toList() }, ::InetSocketAddress, SSLContext.getDefault())

/**
 * 웹 문서를 GET 으로 읽는다. 주소는 모델이 고르고 응답은 아무나 만들 수 있다고 본다.
 *
 * `HttpClient` 는 이름을 스스로 다시 풀어, 검사할 때와 다른 주소에 접속할 수 있다(DNS rebinding).
 * 그래서 소켓을 직접 열어 [PublicAddresses] 로 검사한 바로 그 주소에 접속하고, 옮겨 갈 때마다 처음부터 다시 검사한다.
 *
 * 인자는 테스트가 이름과 127.0.0.1 의 가짜 서버를 잇고 기다리는 시간을 줄일 때만 바꾼다. 차단 규칙은 바꿀 수 없다.
 */
internal class PageFetcher(
    private val resolve: (String) -> List<InetAddress>,
    private val dial: (InetAddress, Int) -> SocketAddress,
    private val tls: SSLContext,
    private val limit: Duration = TOTAL_LIMIT,
) : PagePort {
    private val log = LoggerFactory.getLogger(javaClass)
    override val provider = PageProvider.HTTP

    override fun read(url: WebUrl): PageOutcome {
        requireNoTransaction()
        return try {
            PageOutcome.Read(Connection().use { connection -> within(limit) { fetch(url, connection) } })
        } catch (e: ReadFailure) {
            PageOutcome.Failed(e.reason, e.status)
        } catch (_: TimeoutException) {
            PageOutcome.Failed(ToolFailure.TIMEOUT)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            PageOutcome.Failed(ToolFailure.UNREACHABLE)
        } catch (e: IOException) {
            log.info("원문을 읽지 못했습니다 cause={}", e.kinds())
            PageOutcome.Failed(ToolFailure.UNREACHABLE)
        } catch (e: Throwable) {
            // 문서가 이상해 파서가 던지는 Error 도 답변을 끊지 않는다
            log.error("원문을 읽다가 실패했습니다 cause={}", e.kinds())
            PageOutcome.Failed(ToolFailure.TOOL_ERROR)
        }
    }

    /** 지금 연 소켓. 닫으면 읽던 스레드가 풀리고, 그 뒤에는 새로 열지 못한다. */
    private class Connection : AutoCloseable {
        private var socket: Socket? = null
        private var closed = false

        @Synchronized
        fun open(): Socket {
            if (closed) throw SocketException("제한 시간이 지났습니다")
            return Socket(Proxy.NO_PROXY).also { socket = it }
        }

        @Synchronized
        override fun close() {
            closed = true
            socket?.close()
        }
    }

    private fun fetch(start: WebUrl, connection: Connection): WebPage {
        var url = start
        repeat(MAX_REDIRECTS + 1) {
            connect(url, connection).use { plain ->
                val reply = exchange(plain, url)
                if (reply.status !in REDIRECTS) return page(url, reply)
                url = next(url, reply)
            }
        }
        throw ReadFailure(ToolFailure.TOO_MANY_REDIRECTS)
    }

    private fun connect(url: WebUrl, connection: Connection): Socket {
        val addresses = resolve(url.host).filterIsInstance<Inet4Address>()
        // 하나라도 막힌 대역이면 접속하지 않는다. 공인 주소를 섞어 보내는 것도 우회 수단이다
        if (!addresses.all(PublicAddresses::allows)) throw ReadFailure(ToolFailure.BLOCKED_ADDRESS)
        var failure: IOException = UnknownHostException()
        for (address in addresses.take(MAX_CONNECTS)) {
            val socket = connection.open()
            try {
                socket.connect(dial(address, url.port), CONNECT_LIMIT.toMillis().toInt())
                return socket
            } catch (e: IOException) {
                socket.close()
                failure = e
            }
        }
        throw failure
    }

    private fun exchange(plain: Socket, url: WebUrl): HttpReply {
        val socket = if (url.secure) secure(plain, url) else plain
        val request = "GET ${url.target} HTTP/1.1\r\nHost: ${url.host}\r\nUser-Agent: $USER_AGENT\r\n" +
            "Accept: text/html, application/xhtml+xml, text/plain;q=0.8\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n"
        socket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
        return HttpReply.read(socket.inputStream)
    }

    private fun secure(plain: Socket, url: WebUrl): SSLSocket {
        val socket = tls.socketFactory.createSocket(plain, url.host, url.port, true) as SSLSocket
        // 켜지 않으면 다른 이름의 인증서도 통과한다
        socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        socket.startHandshake()
        return socket
    }

    private fun next(from: WebUrl, reply: HttpReply): WebUrl {
        val location = reply.header("location").orEmpty()
        if (location.isEmpty()) throw ReadFailure(ToolFailure.HTTP_STATUS, reply.status)
        // 한글 주소를 인코딩하지 않고 UTF-8 로 보내는 서버가 있다
        val to = from.resolve(String(location.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8))
        if (to == null || from.secure && !to.secure) throw ReadFailure(ToolFailure.BLOCKED_ADDRESS)
        return to
    }

    private fun page(url: WebUrl, reply: HttpReply): WebPage {
        if (reply.status != 200) throw ReadFailure(ToolFailure.HTTP_STATUS, reply.status)
        val contentType = reply.header("content-type").orEmpty()
        val mediaType = contentType.substringBefore(';').trim().lowercase()
        if (mediaType !in MEDIA_TYPES) throw ReadFailure(ToolFailure.UNSUPPORTED_TYPE)
        val body = reply.body()
        val charset = CHARSET.find(contentType)
            ?: META_CHARSET.find(String(body, 0, minOf(body.size, META_BYTES), Charsets.ISO_8859_1))
                .takeIf { mediaType != PLAIN_TEXT }
        val source = String(body, charsetOf(charset?.groupValues?.get(1))).removePrefix("\uFEFF")
        val document = parsing { if (mediaType == PLAIN_TEXT) HtmlText(null, null, plainText(source)) else htmlText(source) }
        if (document.text.isEmpty()) throw ReadFailure(ToolFailure.NO_TEXT)
        val text = document.text.cutTo(WebPage.MAX_CHARS)
        return WebPage(url, mediaType, document.title, document.publishedAt, text, text.length < document.text.length)
    }

    private fun charsetOf(name: String?): Charset =
        if (name == null) Charsets.UTF_8 else CHARSETS[name.lowercase()] ?: throw ReadFailure(ToolFailure.UNSUPPORTED_TYPE)
}
