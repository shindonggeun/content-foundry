package foundry

import foundry.domainlayer.job.adapter.out.metrics.WorkflowStateGauges
import foundry.global.metrics.MetricsServer
import foundry.global.metrics.MetricsSettings
import foundry.support.SlowMetricsProcess
import foundry.support.eventually
import foundry.support.request
import foundry.support.scrape
import foundry.support.startWithH2
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Duration

private const val HOST_LINE = "Host: 127.0.0.1"

/** 지표는 켰을 때만, 역할과 관계없이 같은 방식으로, 앱 포트가 아닌 곳에 열린다. */
@ExtendWith(OutputCaptureExtension::class)
class MetricsServerTest {
    @ParameterizedTest
    @ValueSource(strings = ["api", "orchestrator", "worker"])
    fun `nothing is open or sampled by default`(role: String) = start(role).use { context ->
        val server = context.getBean(MetricsServer::class.java)
        assertEquals(false to null, server.isRunning to server.port)
        assertFalse(context.getBeansOfType(WorkflowStateGauges::class.java).values.any { it.isRunning })
        assertFalse("workflow-state" in Thread.getAllStackTraces().keys.map { it.name })
    }

    @ParameterizedTest
    @CsvSource(
        "api, foundry_external_call_seconds_count",
        "orchestrator, foundry_jobs",
        "worker, foundry_job_completions_total",
    )
    fun `every role serves its metrics the same way`(role: String, own: String) = start(role, *STORAGE, "--METRICS_PORT=0").use { context ->
        val body = context.scrape()
        listOf(own, "jvm_memory_used_bytes").forEach { name -> assertTrue(body.lines().any { it.startsWith("$name{") }, name) }
        assertEquals(role == "orchestrator", context.getBeansOfType(WorkflowStateGauges::class.java).values.any { it.isRunning })
        val port = context.port()
        assertEquals(404, request(port, "GET", "/").statusCode())
        assertEquals(404, request(port, "GET", "/actuator/prometheus").statusCode())
        assertEquals(404, request(port, "GET", "/metrics/../metrics").statusCode())
        val refused = request(port, "POST", "/metrics", body = "{}")
        assertEquals(405 to "GET", refused.statusCode() to refused.headers().firstValue("Allow").orElse(null))
        val type = request(port, "GET", "/metrics").headers().firstValue("Content-Type").orElse(null)
        assertEquals("text/plain; version=0.0.4; charset=utf-8", type)
    }

    /** 다른 이름이 127.0.0.1 을 가리켜도(DNS rebinding) 그 이름으로는 읽을 수 없다. */
    @Test
    fun `only allowed host names are answered`() = start("worker", "--METRICS_PORT=0", "--METRICS_ALLOWED_HOSTS=worker-1, localhost").use {
        val port = it.port()
        listOf("Host: localhost", "Host: LOCALHOST:$port", "Host: worker-1:9464").forEach { host -> assertEquals(200, status(port, host), host) }
        listOf(HOST_LINE, "Host: attacker.example:$port", "Host: localhost.attacker.example", "Host:", "X-No-Host: 1")
            .forEach { host -> assertEquals(400, status(port, host), host) }
        assertEquals(400, status(port, "Host: localhost\r\nHost: attacker.example"))
    }

    @Test
    fun `it listens on the loopback address and warns about any other`(output: CapturedOutput) {
        val warning = "지표에는 로그인이 없습니다"
        start("worker", "--METRICS_PORT=0").use {
            assertFalse(warning in output.all)
            val others = InetAddress.getAllByName(InetAddress.getLocalHost().hostName).filter { address -> !address.isLoopbackAddress }
            others.forEach { address -> assertThrows(IOException::class.java) { Socket(address, it.port()).close() } }
        }
        start("worker", "--METRICS_PORT=0", "--METRICS_BIND_ADDRESS=0.0.0.0").use {
            assertTrue(warning in output.all)
            assertEquals(200, status(it.port(), HOST_LINE))
        }
    }

    /** backend/.env 를 함께 읽는 명령이 실행 중인 역할과 같은 포트를 다투면 안 된다. 설정이 틀려도 연결은 해제할 수 있다. */
    @Test
    fun `cli never opens the port`() = start("cli", "--METRICS_PORT=nonsense").use {
        assertEquals(0, it.getBeanNamesForType(MetricsServer::class.java).size)
    }

    @Test
    fun `a port that cannot be opened stops the start`() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
        assertStops("METRICS_PORT 의 ${it.localPort} 포트를 열 수 없습니다", "--METRICS_PORT=${it.localPort}")
    }

    @ParameterizedTest
    @CsvSource(
        "--METRICS_PORT=65536, METRICS_PORT",
        "--METRICS_BIND_ADDRESS=localhost, METRICS_BIND_ADDRESS",
        "--METRICS_BIND_ADDRESS=, METRICS_BIND_ADDRESS",
        "--METRICS_ALLOWED_HOSTS=localhost:9464, METRICS_ALLOWED_HOSTS",
        "--METRICS_ALLOWED_HOSTS=*, METRICS_ALLOWED_HOSTS",
        "--foundry.metrics.state-interval=999ms, state-interval",
    )
    fun `wrong settings stop the start`(setting: String, name: String) = assertStops(name, setting)

    /** 앱이 뜨지 못하면 먼저 연 지표 포트도 닫는다. 남으면 프로세스가 끝나지 않는다. */
    @Test
    fun `the port is closed when the app fails to start`(output: CapturedOutput) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
            assertThrows(Exception::class.java) { start("api", "--METRICS_PORT=0", "--server.port=${it.localPort}").close() }
        }
        val opened = Regex("지표를 엽니다 /127\\.0\\.0\\.1:(\\d+)").find(output.all)!!.groupValues[1].toInt()
        assertThrows(IOException::class.java) { Socket("127.0.0.1", opened).close() }
    }

    /** 요청을 보내다 만 연결이 CPU 수보다 많아도 다음 요청에 답한다. */
    @Test
    fun `unfinished requests do not block the next one`() {
        val server = MetricsServer(MetricsSettings(0, "127.0.0.1", listOf("127.0.0.1"), Duration.ofSeconds(15))) { "metric 1\n" }
        server.start()
        val unfinished = List(minOf(Runtime.getRuntime().availableProcessors() + 1, 15)) { unfinishedRequest(server.port!!) }
        try {
            assertEquals(200, status(server.port!!, HOST_LINE))
        } finally {
            unfinished.forEach { it.close() }
            server.stop()
        }
    }

    /** 자리보다 많이 와도 시간이 지나면 끊고 다시 답한다. */
    @Test
    fun `unfinished requests are cut off`() {
        val process = SlowMetricsProcess.start()
        try {
            val port = process.inputStream.bufferedReader().lineSequence().first { it.startsWith("PORT ") }.substringAfter(' ').toInt()
            val unfinished = List(100) { unfinishedRequest(port) }
            try {
                eventually { runCatching { status(port, HOST_LINE) }.getOrNull() == 200 }
                unfinished.forEach { assertTrue(it.isCutOff()) }
            } finally {
                unfinished.forEach { it.close() }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `a failed scrape says nothing about the cause`(output: CapturedOutput) {
        val settings = MetricsSettings(0, "127.0.0.1", listOf("127.0.0.1"), Duration.ofSeconds(15))
        val server = MetricsServer(settings) { error("PRIVATE") }
        server.start()
        try {
            val response = request(server.port!!, "GET", "/metrics")
            assertEquals(500, response.statusCode())
            assertFalse("PRIVATE" in response.body())
            assertTrue("지표를 모으지 못했습니다 cause=IllegalStateException" in output.all)
            assertFalse("PRIVATE" in output.all)
        } finally {
            server.stop()
        }
        assertFalse(server.isRunning)
    }

    private fun start(role: String, vararg args: String) =
        startWithH2(role, "--PROVIDER_MODE=fake", "--spring.flyway.enabled=false", *args)

    private fun ConfigurableApplicationContext.port() = getBean(MetricsServer::class.java).port!!

    private fun assertStops(reason: String, vararg args: String) {
        val failure = assertThrows(Exception::class.java) { start("worker", *args).close() }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { reason in it.message.orEmpty() }, "$failure")
    }

    private fun unfinishedRequest(port: Int) = Socket("127.0.0.1", port).apply {
        getOutputStream().write("GET /metrics HTTP/1.1\r\n$HOST_LINE\r\n".toByteArray())
    }

    /** 끊긴 연결은 읽으면 끝이거나 reset 이다. 살아 있으면 시간 초과가 난다. */
    private fun Socket.isCutOff(): Boolean = try {
        soTimeout = 20_000
        getInputStream().read() == -1
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    /** HttpClient 는 Host 를 바꾸지 못하게 막으므로 직접 보낸다. */
    private fun status(port: Int, host: String): Int = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 10_000
        socket.getOutputStream().write("GET /metrics HTTP/1.1\r\n$host\r\nConnection: close\r\n\r\n".toByteArray())
        socket.getInputStream().bufferedReader().readLine().split(" ")[1].toInt()
    }

    private companion object {
        /** 닿지 않는 저장소. API 가 내는 `foundry_*` 는 저장소 호출뿐이고 설정했을 때만 있다. */
        val STORAGE = arrayOf(
            "--STORAGE_ENDPOINT=http://127.0.0.1:1", "--STORAGE_BUCKET=test", "--STORAGE_ACCESS_KEY=test", "--STORAGE_SECRET_KEY=test",
        )
    }
}
