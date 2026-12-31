package foundry.domainlayer.connection.adapter.out.youtube

import com.sun.net.httpserver.HttpServer
import foundry.domainlayer.connection.application.port.out.ExchangeResult
import foundry.domainlayer.connection.application.port.out.GoogleRefresh
import foundry.support.randomMfaKey
import foundry.support.reply
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 응답이 없거나 늦을 때의 판정. 응답의 내용은 `YouTubeConnectionApiPostgresTest` 가 본다. */
class GoogleOAuthClientTest {
    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { it.executor = executor; it.start() }
    private val release = CountDownLatch(1)

    @AfterEach
    fun stop() {
        release.countDown()
        server.stop(0)
        executor.shutdownNow()
    }

    @Test
    fun `request that never left is refused, not lost`() {
        val closed = ServerSocket(0).use { it.localPort }
        val client = client("http://127.0.0.1:$closed")
        assertEquals(ExchangeResult.Refused, client.exchange("code", "verifier"))
        assertEquals(GoogleRefresh.Deferred, client.refresh("refresh"))
        assertNull(client.myChannels("access"))
        assertFalse(client.revoke("refresh"))
    }

    @Test
    fun `late answer is lost`() {
        server.createContext("/") { release.await(); it.close() }
        val client = client(timeout = Duration.ofMillis(200))
        assertEquals(ExchangeResult.Lost, client.exchange("code", "verifier"))
        assertEquals(GoogleRefresh.Deferred, client.refresh("refresh"))
        assertNull(client.myChannels("access"))
        assertFalse(client.revoke("refresh"))
    }

    @Test
    fun `redirect is not followed`() {
        val followed = AtomicInteger()
        server.createContext("/") { it.responseHeaders.add("Location", "/elsewhere"); it.reply(307, "") }
        server.createContext("/elsewhere") { followed.incrementAndGet(); it.reply(200, "{}") }
        assertEquals(ExchangeResult.Lost, client().exchange("code", "verifier"))
        assertFalse(client().revoke("refresh"))
        assertEquals(0, followed.get())
    }

    @Test
    fun `interrupted exchange is lost and keeps the interrupt`() {
        val arrived = CountDownLatch(1)
        server.createContext("/") { arrived.countDown(); release.await(); it.close() }
        val caller = Thread.currentThread()
        Thread.startVirtualThread { arrived.await(); caller.interrupt() }
        val result = client().exchange("code", "verifier")
        assertTrue(Thread.interrupted())
        assertEquals(ExchangeResult.Lost, result)
    }

    private fun client(base: String = "http://127.0.0.1:${server.address.port}", timeout: Duration = Duration.ofSeconds(10)) =
        GoogleOAuthClient(
            GoogleEndpoints(URI("$base/authorize"), URI("$base/token"), URI("$base/revoke"), URI("$base/channels")),
            YouTubeProperties("client", "secret", "http://127.0.0.1/callback", randomMfaKey(), emptyList()),
            timeout,
        )
}
