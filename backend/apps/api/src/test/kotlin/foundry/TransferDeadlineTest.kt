package foundry

import foundry.application.asset.TransferLimits
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.AssetClient
import foundry.support.StorageApiTest
import foundry.support.StorageProbe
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
import java.io.ByteArrayOutputStream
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
    private val storage: StorageProbe,
) {
    private lateinit var api: AssetClient
    private lateinit var channel: UUID

    @BeforeEach
    fun createChannel() {
        api = AssetClient(port, jdbc.addUser(passwords, admin = true).openSession(port))
        channel = newChannel(port, api.session)
    }

    @Test
    fun `slow uploads give their slots back`() {
        val file = TestFile.mp4()
        val slow = List(2) { api.created(channel, file) }
        val waiting = api.created(channel, file)
        val calls = storage.calls.get()
        val sockets = slow.map { startUpload(it, file, SENT) }
        try {
            within("두 요청이 저장소에 보내는 중이다") { storage.calls.get() == calls + 2 }
            assertEquals(503, api.put(waiting, file.bytes).statusCode())
            var next = SENT
            within("제한 시간 뒤 자리가 돌아온다") {
                sockets.forEach { it.send(file, next) }
                next++
                api.put(waiting, file.bytes).statusCode() == 204
            }
        } finally {
            sockets.forEach { it.close() }
        }
        slow.forEach { assertEquals(emptyList<Any>(), TestMinio.uploads(channel, it)) }
    }

    /** 저장소 요청을 시작하기 전이라 저장소의 제한 시간이 걸리지 않는 구간이다. */
    @Test
    fun `slow upload ends even before its format is known`() {
        val file = TestFile.mp4()
        startUpload(api.created(channel, file), file, 1).use { socket ->
            var next = 1
            within("제한 시간 뒤 응답이 온다") {
                socket.send(file, next)
                next++
                // 형식을 확인하는 16바이트를 다 보내기 전에 끝나야 한다
                assertTrue(next < 16, "${next}바이트를 보냈다")
                Thread.sleep(400)
                socket.getInputStream().available() > 0
            }
            val status = socket.getInputStream().bufferedReader().readLine()
            assertTrue(status.startsWith("HTTP/1.1 400"), status)
        }
    }

    @Test
    fun `slow download is cut off before the end`() {
        val file = TestFile.mp4(SIZE)
        val id = api.imported(channel, file)
        connect(id, "GET").use { socket ->
            Thread.sleep(SHORT.toMillis() + 500)
            val received = ByteArrayOutputStream()
            try {
                socket.getInputStream().transferTo(received)
            } catch (_: IOException) {
                // 남은 데이터를 버리고 끊으면 읽기가 실패한다
            }
            val status = received.toString(Charsets.ISO_8859_1).lineSequence().first()
            assertTrue(status.startsWith("HTTP/1.1 200"), status)
            assertTrue(received.size() in 10_000 until SIZE, "${received.size()} 바이트를 받았다")
        }
    }

    private fun startUpload(id: UUID, file: TestFile, count: Int): Socket =
        connect(id, "PUT", "X-CSRF-Token: ${api.session.csrfToken}", "Content-Length: ${file.bytes.size}")
            .also { it.getOutputStream().write(file.bytes, 0, count) }

    /** 한 바이트를 더 보낸다. 서버가 이미 끊었으면 쓰기가 실패한다. */
    private fun Socket.send(file: TestFile, index: Int) = try {
        getOutputStream().write(file.bytes, index, 1)
    } catch (_: IOException) {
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
        const val SENT = 1000
    }
}

private val SHORT: Duration = Duration.ofSeconds(3)

@TestConfiguration(proxyBeanMethods = false)
class ShortTransfers {
    @Bean
    @Primary
    fun shortTransferLimits() = TransferLimits(uploadTime = SHORT, downloadTime = SHORT)
}
