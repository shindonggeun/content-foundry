package foundry.domainlayer.provider.adapter.out.googlevideo

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 유일한 전송 구현. 주소를 인자로 받지 않고 리디렉션과 프록시도 쓰지 않는다. */
internal class FakeVideoServer : VideoTransport, AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val client = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(3))
        .build()
    private val replies = ConcurrentLinkedQueue<VideoReply>()
    val calls = CopyOnWriteArrayList<String>()
    val bodies = CopyOnWriteArrayList<ByteArray>()

    init {
        server.createContext("/") { exchange ->
            exchange.use {
                calls += "${it.requestMethod} ${it.requestURI}"
                if (it.requestMethod == "POST") bodies += it.requestBody.readAllBytes()
                val reply = replies.poll() ?: return@use // 접수하고 응답을 잃은 경우
                it.responseHeaders.set("Content-Type", "application/json")
                it.sendResponseHeaders(reply.status, reply.body.size.toLong())
                it.responseBody.write(reply.body)
            }
        }
        server.start()
    }

    fun reply(json: String, status: Int = 200) {
        replies.add(VideoReply(status, json.toByteArray()))
    }

    fun video(bytes: ByteArray) {
        replies.add(VideoReply(200, bytes))
    }

    override fun post(path: String, body: ByteArray) =
        send(request(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)))

    override fun get(path: String, maxBytes: Int) = send(request(path).GET(), maxBytes)

    private fun request(path: String) = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}$path"))
        .timeout(Duration.ofSeconds(5))

    private fun send(request: HttpRequest.Builder, maxBytes: Int = 256 * 1024): VideoReply {
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
        return response.body().use { stream ->
            // ofInputStream은 헤더 수신으로 요청 타이머가 끝나므로 본문에도 제한을 둔다.
            val body = FutureTask { stream.readNBytes(maxBytes + 1) }
            Thread.startVirtualThread(body)
            try {
                VideoReply(response.statusCode(), body.get(5, TimeUnit.SECONDS))
            } catch (_: TimeoutException) {
                throw IOException("영상 응답 시간 초과")
            } catch (_: ExecutionException) {
                throw IOException("영상 응답 읽기 실패")
            }
        }
    }

    override fun close() {
        server.stop(0)
        client.close()
    }
}
