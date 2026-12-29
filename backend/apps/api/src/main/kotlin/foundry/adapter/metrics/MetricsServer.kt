package foundry.adapter.metrics

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * `GET /metrics` 하나만 여는 서버. 웹 서버가 없는 역할도 같은 방식으로 내고, API 포트에는 열지 않는다(ADR-047).
 * 로그인이 없으므로 응답에는 고정된 문장과 지표만 있다.
 */
class MetricsServer(private val settings: MetricsSettings, private val scrape: () -> String) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    /** 실제로 연 포트. */
    val port: Int? get() = server?.address?.port

    override fun start() {
        val port = settings.port ?: return
        // JDK 서버는 요청을 끝까지 보내지 않는 연결을 끊지 않는다. 이 JVM 에서 서버를 처음 만들 때 한 번만 읽는 값이다
        if (System.getProperty(MAX_REQUEST_SECONDS) == null) System.setProperty(MAX_REQUEST_SECONDS, "5")
        val opened = try {
            HttpServer.create(InetSocketAddress(settings.address, port), 0)
        } catch (e: IOException) {
            throw IllegalStateException("METRICS_PORT 의 $port 포트를 열 수 없습니다. 같은 호스트에서는 역할마다 다른 포트를 씁니다", e)
        }
        // 정하지 않으면 연결을 받는 스레드가 처리까지 해서, 요청을 보내다 만 연결 하나가 다음 요청을 막는다.
        // 가상 스레드는 요청을 읽는 동안 carrier 를 놓지 않아 CPU 수만큼의 연결에 막힌다
        executor = Executors.newFixedThreadPool(THREADS) { Thread(it, "metrics-http").apply { isDaemon = true } }
        opened.executor = executor
        opened.createContext("/") { exchange -> exchange.use(::handle) }
        opened.start()
        server = opened
        log.info("지표를 엽니다 {}", opened.address)
        if (!settings.address.isLoopbackAddress) log.warn("지표에는 로그인이 없습니다. METRICS_BIND_ADDRESS 는 사설망 안에서만 닿게 둡니다")
    }

    override fun stop() {
        server?.stop(0)
        server = null
        executor?.shutdownNow()
        executor = null
    }

    override fun isRunning() = server != null

    /** 구독보다 먼저 열고 나중에 닫는다. 그 뒤 종료 유예 동안 끝난 작업은 읽을 수 없다. */
    override fun getPhase() = 0

    private fun handle(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            exchange.responseHeaders.add("Allow", "GET")
            return exchange.sendResponseHeaders(405, -1)
        }
        // DNS rebinding. API 의 HostFilter 와 같은 이유다
        val host = exchange.requestHeaders["Host"]?.singleOrNull()?.substringBefore(':')?.lowercase()
        if (host !in settings.allowedHosts) return exchange.respond(400, "허용하지 않은 Host 입니다\n")
        if (exchange.requestURI.path != "/metrics") return exchange.respond(404, "없는 경로입니다\n")
        val body = try {
            scrape()
        } catch (failure: Exception) {
            log.warn("지표를 모으지 못했습니다 cause={}", failure.kinds())
            return exchange.respond(500, "지표를 모으지 못했습니다\n")
        }
        exchange.respond(200, body)
    }

    private fun HttpExchange.respond(status: Int, body: String) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private companion object {
        const val MAX_REQUEST_SECONDS = "sun.net.httpserver.maxReqTime"
        const val THREADS = 16
    }
}
