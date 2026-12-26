package foundry.adapter.chatgpt

import foundry.application.connection.ConnectionException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodySubscriber
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException

internal val json: JsonMapper = JsonMapper.builder().build()

/** 연결하지 못해 요청을 보내지 않은 것이 확실하다. */
class NotSentException(val reason: String) : ConnectionException("인증 서버에 연결하지 못했습니다($reason).")

/** 응답을 잃었거나 읽을 수 없어 서버가 무엇을 처리했는지 알 수 없다. */
class LostResponseException(val reason: String) :
    ConnectionException("인증 서버의 응답을 확인하지 못했습니다($reason). 자동으로 다시 보내지 않습니다.")

class Reply(val status: Int, private val body: ByteArray) {
    /** 성공한 응답의 JSON 객체. 읽을 수 없으면 null. */
    fun json(): JsonNode? = parseJson(body)?.takeIf { status == 200 && it.isObject }

    /** `{"error":{"code"}}`, OAuth 의 `{"error":"..."}`, `{"detail"}` 에서 코드만 꺼낸다. */
    fun errorCode(): String? {
        val root = parseJson(body)
        val error = root?.get("error") ?: root?.get("detail") ?: return null
        return safeErrorCode(if (error.isString) error.stringValue() else error.text("code") ?: error.text("type"))
    }
}

/** 리디렉션을 따라가지 않고, 호출마다 전체 시간과 응답 크기를 제한한다. */
internal class Http(connectTimeout: Duration) {
    private val client by lazy {
        HttpClient.newBuilder().connectTimeout(connectTimeout).followRedirects(HttpClient.Redirect.NEVER).build()
    }

    fun get(uri: URI, timeout: Duration): Reply = send(request(uri).GET().build(), timeout)

    fun postForm(uri: URI, form: Map<String, String>, timeout: Duration): Reply = send(
        request(uri).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(BodyPublishers.ofString(formEncode(form))).build(),
        timeout,
    )

    private fun request(uri: URI) = HttpRequest.newBuilder(uri).header("User-Agent", "content-foundry")

    private fun send(request: HttpRequest, timeout: Duration): Reply {
        val status = AtomicInteger()
        val call = client.sendAsync(request) { head ->
            status.set(head.statusCode())
            LimitedBody()
        }
        // 거절이라는 답은 이미 받았으므로 본문이 끊기거나 늦어도 유실이 아니다
        fun refused() = status.get().takeIf { it != 0 && it != 200 }?.let { Reply(it, ByteArray(0)) }
        return try {
            val response = call.get(timeout.toNanos(), NANOSECONDS)
            Reply(response.statusCode(), response.body())
        } catch (_: TimeoutException) {
            refused() ?: throw LostResponseException("timeout")
        } catch (e: ExecutionException) {
            refused() ?: throw failure(e)
        } finally {
            call.cancel(true)
        }
    }

    private fun failure(e: ExecutionException): ConnectionException {
        val causes = generateSequence<Throwable>(e) { it.cause }.take(8).toList()
        return when {
            causes.any { it is ConnectException || it is HttpConnectTimeoutException } -> NotSentException("connect_failed")
            // 연결된 뒤의 SSLException 은 요청이 나간 뒤일 수 있어 넣지 않는다
            causes.any { it is SSLHandshakeException } -> NotSentException("tls_failed")
            else -> LostResponseException("connection_lost")
        }
    }

    /** 한도를 넘으면 그만 읽고 빈 본문으로 끝낸다. 읽을 수 없는 응답과 같게 처리된다. */
    private class LimitedBody : BodySubscriber<ByteArray> {
        private val result = CompletableFuture<ByteArray>()
        private val received = ByteArrayOutputStream()
        private lateinit var subscription: Flow.Subscription

        override fun getBody() = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(chunks: List<ByteBuffer>) {
            chunks.forEach { chunk -> received.write(ByteArray(chunk.remaining()).also(chunk::get)) }
            if (received.size() > MAX_BODY_BYTES) {
                subscription.cancel()
                result.complete(ByteArray(0))
            }
        }

        override fun onError(failure: Throwable) {
            result.completeExceptionally(failure)
        }

        override fun onComplete() {
            result.complete(received.toByteArray())
        }
    }

    private companion object {
        const val MAX_BODY_BYTES = 1024 * 1024
    }
}

internal fun formEncode(form: Map<String, String>): String =
    form.entries.joinToString("&") { (key, value) -> "${key.urlEncoded()}=${value.urlEncoded()}" }

private fun String.urlEncoded() = URLEncoder.encode(this, Charsets.UTF_8)

internal fun parseJson(bytes: ByteArray): JsonNode? = try {
    json.readTree(bytes)
} catch (_: JacksonException) {
    null
}

/** 문자열 필드만 읽는다. 없거나 다른 형이면 null. */
internal fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue()

private val ERROR_CODE = Regex("[a-z][a-z0-9]{0,23}([_.][a-z0-9]{1,24})*")

/** 정해진 모양의 코드만 로그와 화면에 낸다. 그 밖의 글에는 식별자가 섞일 수 있다. */
internal fun safeErrorCode(value: String?): String? =
    value?.takeIf { it.length <= 64 && ERROR_CODE.matches(it) && !it.startsWith("oaiapp") }
