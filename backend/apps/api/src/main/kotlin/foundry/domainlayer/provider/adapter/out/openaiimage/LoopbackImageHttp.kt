package foundry.domainlayer.provider.adapter.out.openaiimage

import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodySubscriber
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.atomic.AtomicBoolean

internal class LoopbackImageReply(val status: Int, val retryAfter: String?, val body: ByteArray)

internal class LoopbackImageHttp(port: Int, private val fakeCredential: String, private val timeout: Duration) {
    init {
        require(port in 1..65535) { "로컬 서버 포트가 올바르지 않습니다" }
        require(Regex("test-[A-Za-z0-9._~-]{1,128}").matches(fakeCredential)) { "시험 자격 증명이 필요합니다" }
        require(timeout > Duration.ZERO && timeout <= Duration.ofMinutes(1)) { "시험 제한 시간이 올바르지 않습니다" }
    }

    private val endpoint = URI("http://127.0.0.1:$port/v1/images/generations")
    private val client = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY)
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(timeout)
        .build()

    fun post(body: ByteArray, ref: ProviderRequestRef): LoopbackImageReply = try {
        // HTTP 클라이언트가 다시 구독해도 같은 본문을 한 번 더 전송할 수 없다.
        val sent = AtomicBoolean()
        val publisher = BodyPublishers.ofInputStream {
            if (sent.compareAndSet(false, true)) ByteArrayInputStream(body) else null
        }
        val request = HttpRequest.newBuilder(endpoint)
            .timeout(timeout)
            .header("Authorization", "Bearer $fakeCredential")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(BodyPublishers.fromPublisher(publisher, body.size.toLong()))
            .build()
        val call = client.sendAsync(request) { head ->
            val limit = if (head.statusCode() == 200) MAX_IMAGE_REPLY_BYTES else MAX_ERROR_REPLY_BYTES
            BoundedBody(limit)
        }
        try {
            // 헤더 뒤 본문을 다 받을 때까지 같은 제한 시간을 적용한다.
            val reply = call.get(timeout.toNanos(), NANOSECONDS)
            LoopbackImageReply(reply.statusCode(), reply.headers().allValues("Retry-After").singleOrNull(), reply.body())
        } finally {
            call.cancel(true)
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        throw ProviderResponseLostException(ref.value)
    } catch (_: Exception) {
        throw ProviderResponseLostException(ref.value)
    }

    private class BoundedBody(private val limit: Int) : BodySubscriber<ByteArray> {
        private val result = CompletableFuture<ByteArray>()
        private val received = ByteArrayOutputStream()
        private lateinit var subscription: Flow.Subscription

        override fun getBody() = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(chunks: List<ByteBuffer>) {
            if (result.isDone) return
            for (chunk in chunks) {
                val size = chunk.remaining()
                if (size > limit - received.size()) {
                    subscription.cancel()
                    result.completeExceptionally(IOException("로컬 서버 응답 크기 한도를 넘었습니다"))
                    return
                }
                received.writeBytes(ByteArray(size).also(chunk::get))
            }
        }

        override fun onError(failure: Throwable) {
            result.completeExceptionally(failure)
        }

        override fun onComplete() {
            if (!result.isDone) result.complete(received.toByteArray())
        }
    }

    private companion object {
        const val MAX_IMAGE_REPLY_BYTES = 24 * 1024 * 1024
        const val MAX_ERROR_REPLY_BYTES = 64 * 1024
    }
}
