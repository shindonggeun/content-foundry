package foundry

import foundry.application.asset.TransferLimits
import foundry.application.auth.PasswordHasher
import foundry.support.AssetClient
import foundry.support.StorageApiTest
import foundry.support.TestFile
import foundry.support.TestMinio
import foundry.support.addUser
import foundry.support.newChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 조금씩만 보내거나 받는 상대가 전송 자리를 계속 잡지 못한다. 제한 시간만 줄이고 실제 Tomcat 을 거친다. */
@StorageApiTest
@Import(ShortTransfers::class)
class TransferDeadlineTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var api: AssetClient
    private lateinit var channel: UUID

    @BeforeEach
    fun createChannel() {
        api = AssetClient(port, jdbc.addUser(passwords, admin = true).openSession(port))
        channel = newChannel(port, api.session)
    }

    /** 형식을 확인하는 중에 느린 것과 그 뒤에 느린 것이 두 자리를 모두 잡는다. 내용은 맞게 보내 시간만으로 끝나게 한다. */
    @Test
    fun `slow uploads give their slots back`() {
        val file = TestFile.mp4()
        val slow = listOf(1, 1000).map { api.created(channel, file) to it }
        val sockets = slow.map { (id, sent) ->
            connect(id, "PUT", "X-CSRF-Token: ${api.session.csrfToken}", "Content-Length: ${file.bytes.size}")
                .also { it.getOutputStream().write(file.bytes, 0, sent) }
        }
        val waiting = api.created(channel, file)
        var tick = 0
        try {
            within("올리기 자리가 잡힌다") { api.put(waiting, file.bytes).statusCode() == 503 }
            within("제한 시간 뒤 자리가 돌아온다") {
                sockets.zip(slow) { socket, (_, sent) ->
                    // 이미 끊겼으면 쓰기가 실패한다
                    try {
                        socket.getOutputStream().write(file.bytes, sent + tick, 1)
                    } catch (_: IOException) {
                    }
                }
                tick++
                api.put(waiting, file.bytes).statusCode() == 204
            }
        } finally {
            sockets.forEach { it.close() }
        }
        slow.forEach { (id, _) -> assertEquals(emptyList<Any>(), TestMinio.uploads(channel, id)) }
    }

    @Test
    fun `slow download is cut off before the end`() {
        val file = TestFile.mp4(SIZE)
        val id = api.imported(channel, file)
        connect(id, "GET").use { socket ->
            Thread.sleep(SHORT.toMillis() + 500)
            val received = try {
                socket.getInputStream().readAllBytes().size
            } catch (_: IOException) {
                0
            }
            assertTrue(received < SIZE, "$received 바이트를 받았다")
        }
    }

    private fun connect(id: UUID, method: String, vararg headers: String): Socket {
        val socket = Socket()
        // 커널 버퍼가 응답을 통째로 받아 두지 않게 한다
        socket.receiveBufferSize = 64 * 1024
        socket.connect(InetSocketAddress("127.0.0.1", port))
        val head = listOf(
            "$method /api/v1/assets/$id/content HTTP/1.1", "Host: 127.0.0.1", "Cookie: ${api.session.cookie}", *headers, "", "",
        )
        socket.getOutputStream().write(head.joinToString("\r\n").toByteArray())
        return socket
    }

    private fun within(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!done()) {
            assertTrue(System.nanoTime() < end, what)
            Thread.sleep(100)
        }
    }

    private companion object {
        const val SIZE = 20 * 1024 * 1024
    }
}

private val SHORT: Duration = Duration.ofSeconds(3)

@TestConfiguration(proxyBeanMethods = false)
class ShortTransfers {
    @Bean
    @Primary
    fun shortTransferLimits() = TransferLimits(uploadTime = SHORT, downloadTime = SHORT)
}
