package foundry.spike.chatgptplan

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.HttpResponse.BodySubscribers
import java.nio.channels.UnresolvedAddressException
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

val json: JsonMapper = JsonMapper.builder().build()

/** 화면에 그대로 보여도 되는 문장만 담는다. 원인 예외는 토큰이 섞일 수 있어 붙이지 않는다. */
open class SpikeException(message: String) : RuntimeException(message)

/** 요청 결과를 모른다. 자동으로 다시 보내지 않는다. */
class LostResponse(val reason: String) : SpikeException("응답을 받지 못했습니다($reason). 자동으로 다시 보내지 않습니다.")

class Rejected(val status: Int, val error: ErrorCode) : SpikeException("요청이 거절됐습니다($status, $error).")

/** 오류 본문에서 정해진 모양의 code 와 param 만 남긴다. 문장은 식별자가 섞일 수 있어 버린다. */
class ErrorCode(code: String?, param: String?) {
    val code = code?.takeIf { it.length <= 64 && CODE.matches(it) && !it.startsWith("oaiapp") }
    private val param = param?.takeIf { it.length <= 64 && PARAM.matches(it) && !it.startsWith("oaiapp") }

    override fun toString() = (code ?: "code 없음") + (param?.let { " param=$it" } ?: "")

    companion object {
        private val CODE = Regex("[a-z][a-z0-9]{0,23}([_.][a-z0-9]{1,24})*")
        private val PARAM = Regex("[a-z][a-z0-9_]{0,23}([.\\[][a-z0-9_]{1,24}]?)*")

        /** `{"error":{"code","param"}}`, OAuth 의 `{"error":"..."}`, `{"detail"}`, 스트림의 오류 이벤트를 읽는다. */
        fun of(body: JsonNode?): ErrorCode {
            val error = body?.get("error") ?: body?.get("detail") ?: body
            if (error == null || error.isString) return ErrorCode(error?.stringValue(), null)
            return ErrorCode(error.text("code") ?: error.text("type").takeIf { it != "error" }, error.text("param"))
        }
    }
}

class Timeouts(
    val connect: Duration = Duration.ofSeconds(15),
    val request: Duration = Duration.ofSeconds(30),
    /** 스트림에서 다음 조각을 기다리는 시간. */
    val streamIdle: Duration = Duration.ofMinutes(3),
    val streamTotal: Duration = Duration.ofMinutes(10),
    val login: Duration = Duration.ofMinutes(5),
)

class Reply(val status: Int, private val body: ByteArray) {
    /** 성공이면 JSON 본문, 아니면 [Rejected]. */
    fun jsonOrThrow(): JsonNode {
        if (status != 200) throw rejected()
        return parseJson(body)?.takeIf { it.isObject } ?: throw SpikeException("응답이 JSON 객체가 아닙니다.")
    }

    fun rejected() = Rejected(status, ErrorCode.of(parseJson(body)))
}

/** 리디렉션을 따라가지 않고, 모든 호출에 시간 제한을 둔다. */
class Http(private val timeouts: Timeouts) {
    private val client = HttpClient.newBuilder()
        .connectTimeout(timeouts.connect)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    fun get(uri: URI, bearer: String? = null): Reply = send(request(uri, bearer).GET().build())

    fun postForm(uri: URI, form: Map<String, String>): Reply = send(
        request(uri).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(formEncode(form))).build(),
    )

    /** 200 이면 본문 조각을 [onChunk] 에 넘기고 null 을, 아니면 응답을 돌려준다. [onChunk] 가 false 면 그만 읽는다. */
    fun postStream(uri: URI, bearer: String, body: ByteArray, onChunk: (ByteArray) -> Boolean): Reply? {
        val request = request(uri, bearer)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val signals = LinkedBlockingQueue<Signal>()
        val call = client.sendAsync(request) { info ->
            signals.put(Signal.Head(info.statusCode()))
            BodySubscribers.ofByteArrayConsumer { chunk -> chunk.ifPresent { signals.put(Signal.Chunk(it)) } }
        }
        call.whenComplete { _, failure -> signals.put(Signal.End(failure)) }

        val deadline = System.nanoTime() + timeouts.streamTotal.toNanos()
        var status = 0
        var errorBody = ByteArray(0)
        try {
            while (true) {
                val wait = minOf(timeouts.streamIdle.toNanos(), deadline - System.nanoTime())
                when (val signal = signals.poll(wait, NANOSECONDS) ?: throw LostResponse("timeout")) {
                    is Signal.Head -> status = signal.status
                    is Signal.Chunk -> if (status != 200) errorBody += signal.bytes else if (!onChunk(signal.bytes)) return null
                    is Signal.End -> {
                        signal.failure?.let { throw lost(it) }
                        return if (status == 200) null else Reply(status, errorBody)
                    }
                }
            }
        } finally {
            call.cancel(true)
        }
    }

    private fun request(uri: URI, bearer: String? = null): HttpRequest.Builder = HttpRequest.newBuilder(uri)
        .header("User-Agent", "content-foundry-spike")
        .apply { bearer?.let { header("Authorization", "Bearer $it") } }

    private fun send(request: HttpRequest): Reply {
        val call = client.sendAsync(request, BodyHandlers.ofByteArray())
        try {
            val response = call.get(timeouts.request.toNanos(), NANOSECONDS)
            return Reply(response.statusCode(), response.body())
        } catch (_: TimeoutException) {
            throw LostResponse("timeout")
        } catch (e: ExecutionException) {
            throw lost(e)
        } finally {
            call.cancel(true)
        }
    }

    private fun lost(failure: Throwable): LostResponse {
        val causes = generateSequence(failure) { it.cause }.take(8).toList()
        return LostResponse(
            when {
                causes.any { it is SSLException } -> "tls_failed"
                causes.any { it is ConnectException || it is HttpConnectTimeoutException || it is UnresolvedAddressException } ->
                    "connect_failed"
                else -> "connection_lost"
            },
        )
    }

    private sealed interface Signal {
        class Head(val status: Int) : Signal
        class Chunk(val bytes: ByteArray) : Signal
        class End(val failure: Throwable?) : Signal
    }
}

fun formEncode(form: Map<String, String>): String =
    form.entries.joinToString("&") { (key, value) -> "${key.urlEncoded()}=${value.urlEncoded()}" }

private fun String.urlEncoded() = URLEncoder.encode(this, Charsets.UTF_8)

fun parseJson(bytes: ByteArray): JsonNode? = try {
    json.readTree(bytes)
} catch (_: JacksonException) {
    null
}

/** 문자열 필드만 읽는다. 없거나 다른 형이면 null. */
fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue()

/** 서버가 준 글을 화면에 낼 때 터미널 제어 문자를 뺀다. */
fun String.printable(): String = filter { it == '\n' || it == '\t' || !it.isISOControl() }
