package foundry.domainlayer.connection.adapter.out.chatgpt

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import foundry.domainlayer.connection.domain.model.ConnectionException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 127.0.0.1 에서 로그인 결과를 한 번만 받는다. [port] 를 주면 그 포트만 쓴다. SSH 터널은 포트가 바뀌면 닿지 않는다.
 *
 * 로그인 주소에 식별자가 들어가므로 화면에는 [startUri] 만 알리고, 거기서 실제 로그인 화면으로 보낸다.
 * [startUri] 는 매번 다르고 한 번만 열린다. 같은 서버의 다른 사용자가 주소를 알아내 먼저 열면 운영자가 알아챌 수 있다.
 */
internal class CallbackServer(port: Int?, private val state: String) : AutoCloseable {
    private val result = CompletableFuture<Map<String, String>>()
    private val server = open(port)
    private val origin = "http://127.0.0.1:${server.address.port}"
    val redirectUri = "$origin/auth/callback"
    val startUri = URI("$origin/auth/start/${randomValue()}")
    private val opened = AtomicBoolean()

    fun start(authorizeUri: URI) {
        server.createContext("/") { exchange -> exchange.use { handle(it, authorizeUri) } }
        server.start()
    }

    fun await(timeout: Duration): Map<String, String> = try {
        result.get(timeout.toNanos(), NANOSECONDS)
    } catch (_: TimeoutException) {
        throw ConnectionException("시간 안에 로그인 결과를 받지 못했습니다. login 을 다시 실행하세요.")
    }

    override fun close() = server.stop(0)

    private fun handle(exchange: HttpExchange, authorizeUri: URI) {
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.responseHeaders.add("Referrer-Policy", "no-referrer")
        val path = exchange.requestURI.path
        if (exchange.requestMethod != "GET" || path != startUri.path && path != "/auth/callback") {
            return exchange.respond(404, "없는 주소입니다.")
        }
        if (path == startUri.path) {
            if (opened.getAndSet(true)) {
                return exchange.respond(404, "이미 열린 주소입니다. 직접 열지 않았다면 터미널의 login 을 중단하고 다시 실행하세요.")
            }
            exchange.responseHeaders.add("Location", authorizeUri.toString())
            return exchange.sendResponseHeaders(302, -1)
        }
        val query = parseQuery(exchange.requestURI.rawQuery)
        if (query == null || !query.hasState(state) || result.isDone) {
            return exchange.respond(400, "이 로그인 요청과 맞지 않습니다.")
        }
        try {
            exchange.respond(200, "로그인 응답을 받았습니다. 터미널에서 결과를 확인하세요. 이 창은 닫아도 됩니다.")
        } finally {
            result.complete(query)
        }
    }

    /** 고정된 문장만 보낸다. 요청에서 받은 값을 되비추지 않는다. */
    private fun HttpExchange.respond(status: Int, message: String) {
        val html = "<!doctype html><html lang=\"ko\"><meta charset=\"utf-8\"><title>Content Foundry</title><p>$message</p></html>"
        val bytes = html.toByteArray()
        responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        sendResponseHeaders(status, bytes.size.toLong())
        // 닫아야 전송된다. 그 뒤에 서버를 멈춰야 브라우저가 이 화면을 받는다
        responseBody.use { it.write(bytes) }
    }

    private fun open(port: Int?): HttpServer = try {
        bind(port ?: DEFAULT_PORT)
    } catch (_: SocketException) {
        // 이미 쓰는 포트이거나 Windows 가 예약한 범위다
        if (port != null) throw ConnectionException("$port 포트를 열 수 없습니다. 쓰고 있는 프로그램을 끄거나 다른 포트를 적으세요.")
        bind(0)
    }

    private fun bind(port: Int) = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 0)

    private companion object {
        const val DEFAULT_PORT = 1455
    }
}

/** 콜백 주소의 쿼리. 같은 이름이 두 번 오거나 풀 수 없으면 null. */
internal fun parseQuery(raw: String?): Map<String, String>? = try {
    val pairs = raw.orEmpty().split("&").filter { it.isNotEmpty() }.map {
        URLDecoder.decode(it.substringBefore("="), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter("=", ""), Charsets.UTF_8)
    }
    pairs.toMap().takeIf { it.size == pairs.size }
} catch (_: IllegalArgumentException) {
    null
}

/** 이 로그인의 콜백인지. 비교하는 시간으로 [state] 를 알아낼 수 없게 한다. */
internal fun Map<String, String>.hasState(state: String): Boolean =
    MessageDigest.isEqual(get("state").orEmpty().toByteArray(), state.toByteArray())
