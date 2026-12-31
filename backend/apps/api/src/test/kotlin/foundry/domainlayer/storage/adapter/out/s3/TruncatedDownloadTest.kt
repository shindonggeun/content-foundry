package foundry.domainlayer.storage.adapter.out.s3

import com.sun.net.httpserver.HttpServer
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.support.TestMinio
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID

/** SDK 는 `Content-Length` 보다 일찍 닫힌 연결을 파일의 끝으로 알려 준다. 그대로 두면 멀쩡한 파일이 손상된 것이 된다. */
class TruncatedDownloadTest {
    private val key = FinalKey(UUID.randomUUID(), UUID.randomUUID(), "mp4")

    @Test
    fun `다 받기 전에 끊긴 다운로드는 읽기 실패다`() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        var sent = 40_000
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 100_000)
            exchange.responseBody.write(ByteArray(sent))
            // 다 보내지 않고 닫으면 연결이 끊긴다
            exchange.close()
        }
        server.start()
        try {
            val properties = StorageProperties(
                endpoint = "http://localhost:${server.address.port}", region = "us-east-1", bucket = "test", accessKey = "test", secretKey = "test-secret",
            )
            val storage = TestMinio.storage(properties)
            assertThrows(IOException::class.java) { storage.open(key).use { it.readAllBytes() } }
            assertThrows(IOException::class.java) { storage.open(key, ByteRange(0, 99_999)).use { it.readAllBytes() } }
            sent = 100_000
            assertEquals(100_000, storage.open(key).use { it.readAllBytes() }.size)
        } finally {
            server.stop(0)
        }
    }
}
