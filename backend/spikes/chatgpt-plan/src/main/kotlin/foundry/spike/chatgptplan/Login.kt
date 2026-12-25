package foundry.spike.chatgptplan

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeoutException

/** 첫 등록에만 쓰는 이름이다. 저장하거나 토큰 교환에 쓰지 않는다. */
const val DYNAMIC_CLIENT = "dynamic_agent_client"
private const val AGENT_NAME = "Content Foundry"
private const val SCOPE = "openid profile email offline_access resource.invoke $PLAN_SCOPE"

/** 로그인 한 번에만 쓰는 값. */
class Attempt {
    val state = randomValue()
    val nonce = randomValue()
    val verifier = randomValue()

    fun authorizeUri(endpoints: Endpoints, saved: Credentials, redirectUri: String): URI {
        val challenge = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        val query = buildMap {
            put("client_id", saved.clientId ?: DYNAMIC_CLIENT)
            if (saved.clientId == null) put("agent_name_hint", AGENT_NAME)
            put("ext_agent_host_id", saved.hostId)
            put("response_type", "code")
            put("redirect_uri", redirectUri)
            put("scope", SCOPE)
            put("resource", endpoints.api)
            put("state", state)
            put("nonce", nonce)
            put("code_challenge", BASE64.encodeToString(challenge))
            put("code_challenge_method", "S256")
        }
        return URI("${endpoints.authorize}?${formEncode(query)}")
    }

}

private val RANDOM = SecureRandom()
private val BASE64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

private fun randomValue() = BASE64.encodeToString(ByteArray(32).also(RANDOM::nextBytes))

/**
 * 127.0.0.1 에서 로그인 결과를 한 번만 받는다.
 * 주소에 식별자가 들어가므로 화면에는 [startUri] 만 알리고, 거기서 실제 로그인 화면으로 보낸다.
 * [startUri] 는 매번 달라 같은 PC 의 다른 사용자가 state 를 읽어 갈 수 없다.
 */
class CallbackServer(port: Int, private val state: String) : AutoCloseable {
    private val result = CompletableFuture<Map<String, String>>()
    private val server = bind(port)
    private val origin = "http://127.0.0.1:${server.address.port}"
    val redirectUri = "$origin/auth/callback"
    val startUri = URI("$origin/auth/start/${randomValue()}")

    fun start(authorizeUri: URI) {
        server.createContext("/") { exchange -> exchange.use { handle(it, authorizeUri) } }
        server.start()
    }

    fun await(timeout: Duration): Map<String, String> = try {
        result.get(timeout.toNanos(), NANOSECONDS)
    } catch (_: TimeoutException) {
        throw SpikeException("시간 안에 로그인 결과를 받지 못했습니다. login 을 다시 실행하세요.")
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
            exchange.responseHeaders.add("Location", authorizeUri.toString())
            return exchange.sendResponseHeaders(302, -1)
        }
        val query = parseQuery(exchange.requestURI.rawQuery)
        val sameState = MessageDigest.isEqual(query?.get("state").orEmpty().toByteArray(), state.toByteArray())
        if (query == null || !sameState || result.isDone) {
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

    private fun bind(port: Int): HttpServer {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        return try {
            HttpServer.create(InetSocketAddress(loopback, port), 0)
        } catch (_: SocketException) {
            // 이미 쓰는 포트이거나 Windows 가 예약한 범위다
            HttpServer.create(InetSocketAddress(loopback, 0), 0)
        }
    }

    /** 같은 이름이 두 번 오거나 풀 수 없으면 null. */
    private fun parseQuery(raw: String?): Map<String, String>? = try {
        val pairs = raw.orEmpty().split("&").filter { it.isNotEmpty() }.map {
            URLDecoder.decode(it.substringBefore("="), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter("=", ""), Charsets.UTF_8)
        }
        pairs.toMap().takeIf { it.size == pairs.size }
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** 발급된 client_id. 처음 등록할 때만 콜백에 들어 있다. */
fun issuedClientId(callback: Map<String, String>, saved: String?): String {
    val issued = callback["client_id"] ?: saved ?: throw SpikeException("로그인 응답에 발급된 client_id 가 없습니다.")
    if (saved != null && issued != saved) throw SpikeException("로그인 응답의 client_id 가 저장된 값과 다릅니다.")
    if (issued == DYNAMIC_CLIENT || !issued.matches(Regex("[A-Za-z0-9._-]{1,200}"))) {
        throw SpikeException("로그인 응답의 client_id 형식이 예상과 다릅니다.")
    }
    return issued
}
