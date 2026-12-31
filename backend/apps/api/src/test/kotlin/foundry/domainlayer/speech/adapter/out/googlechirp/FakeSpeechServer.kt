package foundry.domainlayer.speech.adapter.out.googlechirp

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** 유일한 전송 구현. 주소를 인자로 받지 않고 리디렉션과 프록시도 쓰지 않는다. */
internal class FakeSpeechServer(private val timeout: Duration = Duration.ofSeconds(5)) : SpeechTransport, AutoCloseable {
    private class Reply(val status: Int, val body: ByteArray, val retryAfter: String?, val missingBytes: Int)

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val client = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY)
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(3))
        .build()
    private val replies = ConcurrentLinkedQueue<Reply>()
    private val closing = CountDownLatch(1)

    @Volatile
    var silent = false
    val calls = CopyOnWriteArrayList<String>()
    val bodies = CopyOnWriteArrayList<ByteArray>()

    init {
        server.createContext("/") { exchange ->
            exchange.use {
                bodies += it.requestBody.readAllBytes()
                calls += "${it.requestMethod} ${it.requestURI}"
                if (silent) closing.await()
                val reply = replies.poll() ?: return@use // 접수하고 응답을 잃은 경우
                it.responseHeaders.set("Content-Type", "application/json")
                reply.retryAfter?.let { value -> it.responseHeaders.set("Retry-After", value) }
                it.sendResponseHeaders(reply.status, (reply.body.size + reply.missingBytes).toLong())
                it.responseBody.write(reply.body)
            }
        }
        server.start()
    }

    /** [missingBytes] 는 알린 길이보다 덜 보내고 끊는 바이트 수다. */
    fun reply(body: String, status: Int = 200, retryAfter: String? = null, missingBytes: Int = 0) {
        replies.add(Reply(status, body.toByteArray(), retryAfter, missingBytes))
    }

    override fun post(path: String, body: ByteArray, maxBytes: Int): SpeechReply {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}$path")).timeout(timeout)
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        return response.body().use { stream ->
            // ofInputStream은 헤더 수신으로 요청 타이머가 끝나므로 본문에도 제한을 둔다.
            val read = FutureTask { stream.readNBytes(maxBytes + 1) }
            Thread.startVirtualThread(read)
            SpeechReply(
                response.statusCode(), read.get(timeout.toMillis(), TimeUnit.MILLISECONDS),
                response.headers().firstValue("Retry-After").orElse(null),
            )
        }
    }

    override fun close() {
        closing.countDown()
        server.stop(0)
        client.close()
    }
}
