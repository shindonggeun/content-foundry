package foundry.domainlayer.search.adapter.out.http

import foundry.domainlayer.search.domain.model.PublicAddresses
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.error.kinds
import foundry.global.transaction.requireNoTransaction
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
import java.time.Duration
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

private val TOTAL_LIMIT = Duration.ofSeconds(20)
private val CONNECT_LIMIT = Duration.ofSeconds(5)
private const val MAX_CONNECTS = 2
private const val MAX_REDIRECTS = 3

private val REDIRECTS = setOf(301, 302, 303, 307, 308)

/** 운영에서 쓰는 배선. 설정이나 프로필로 바꾸는 길은 없다. */
internal fun webGet() =
    WebGet({ InetAddress.getAllByName(it).toList() }, ::InetSocketAddress, SSLContext.getDefault())

/**
 * 외부 주소를 GET 으로 읽는다. 외부에서 온 주소에 접속하는 코드는 여기에만 둔다. 응답은 아무나 만들 수 있다고 본다.
 *
 * `HttpClient` 는 이름을 스스로 다시 풀어, 검사할 때와 다른 주소에 접속할 수 있다(DNS rebinding).
 * 그래서 소켓을 직접 열어 [PublicAddresses] 로 검사한 바로 그 주소에 접속하고, 옮겨 갈 때마다 처음부터 다시 검사한다.
 *
 * 인자는 테스트가 이름과 127.0.0.1 의 가짜 서버를 잇고 기다리는 시간을 줄일 때만 바꾼다. 차단 규칙은 바꿀 수 없다.
 */
internal class WebGet(
    private val resolve: (String) -> List<InetAddress>,
    private val dial: (InetAddress, Int) -> SocketAddress,
    private val tls: SSLContext,
    private val limit: Duration = TOTAL_LIMIT,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 200 응답을 [read] 로 읽는다. 접속부터 [read] 까지 합쳐 제한 시간 안에 끝난다.
     * 실패는 [failed] 가 받은 이유로 돌려준다. interrupt 되면 표시를 남긴 채 바로 실패로 끝난다.
     *
     * @param follows 이 주소로 옮겨 가도 되는지. 아니면 접속하지 않고 [ToolFailure.BLOCKED_ADDRESS] 다
     */
    fun <T> get(
        url: WebUrl,
        accept: String,
        failed: (ToolFailure, status: Int?) -> T,
        follows: (WebUrl) -> Boolean = { true },
        read: (WebUrl, HttpReply) -> T,
    ): T {
        requireNoTransaction()
        return try {
            Connection().use { connection -> within(limit) { fetch(url, accept, follows, read, connection) } }
        } catch (e: ReadFailure) {
            failed(e.reason, e.status)
        } catch (_: TimeoutException) {
            failed(ToolFailure.TIMEOUT, null)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failed(ToolFailure.UNREACHABLE, null)
        } catch (e: IOException) {
            log.info("외부 주소를 읽지 못했습니다 cause={}", e.kinds())
            failed(ToolFailure.UNREACHABLE, null)
        } catch (e: Throwable) {
            // 응답이 이상해 파서가 던지는 Error 도 부른 쪽을 끊지 않는다
            log.error("외부 주소를 읽다가 실패했습니다 cause={}", e.kinds())
            failed(ToolFailure.TOOL_ERROR, null)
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

    private fun <T> fetch(
        start: WebUrl,
        accept: String,
        follows: (WebUrl) -> Boolean,
        read: (WebUrl, HttpReply) -> T,
        connection: Connection,
    ): T {
        var url = start
        repeat(MAX_REDIRECTS + 1) {
            connect(url, connection).use { plain ->
                val reply = exchange(plain, url, accept)
                if (reply.status == 200) return read(url, reply)
                if (reply.status !in REDIRECTS) throw ReadFailure(ToolFailure.HTTP_STATUS, reply.status)
                url = next(url, reply).also { if (!follows(it)) throw ReadFailure(ToolFailure.BLOCKED_ADDRESS) }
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

    private fun exchange(plain: Socket, url: WebUrl, accept: String): HttpReply {
        val socket = if (url.secure) secure(plain, url) else plain
        val request = "GET ${url.target} HTTP/1.1\r\nHost: ${url.host}\r\nUser-Agent: $USER_AGENT\r\n" +
            "Accept: $accept\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n"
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
}
