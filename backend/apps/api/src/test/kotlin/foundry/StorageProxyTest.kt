package foundry

import foundry.adapter.storage.S3ObjectStorage
import foundry.adapter.storage.StorageProperties
import foundry.adapter.storage.s3Client
import foundry.application.storage.FinalKey
import foundry.application.storage.StorageUnavailableException
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.UUID

/** 서명한 요청과 파일은 JVM 에 프록시가 설정돼 있어도 저장소로만 간다. */
class StorageProxyTest {
    @Test
    fun `storage requests do not use the JVM proxy`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { proxy ->
            val settings = mapOf("http.proxyHost" to "127.0.0.1", "http.proxyPort" to "${proxy.localPort}")
            val before = settings.mapValues { System.getProperty(it.key) }
            settings.forEach(System::setProperty)
            try {
                // 없는 호스트라 프록시를 쓰지 않으면 이름을 찾다가 실패한다. 프록시로 가면 응답을 기다린다
                val properties = StorageProperties("http://storage.invalid", "us-east-1", "bucket", "key", "secret")
                S3ObjectStorage(s3Client(properties), properties.bucket).use {
                    assertThrows(StorageUnavailableException::class.java) {
                        it.exists(FinalKey(UUID.randomUUID(), UUID.randomUUID(), "png"))
                    }
                }
            } finally {
                before.forEach { (name, value) ->
                    if (value == null) System.clearProperty(name) else System.setProperty(name, value)
                }
            }
            proxy.soTimeout = 200
            assertThrows(SocketTimeoutException::class.java) { proxy.accept() }
        }
    }
}
