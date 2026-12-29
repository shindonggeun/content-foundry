package foundry

import foundry.adapter.storage.S3ObjectStorage
import foundry.adapter.storage.StorageProperties
import foundry.adapter.storage.s3Client
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.AssetClient
import foundry.support.StorageApiTest
import foundry.support.StorageProbe
import foundry.support.TestFile
import foundry.support.TestMinio
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.newChannel
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.util.UUID

/** 저장소 접속 키와 서명은 정상과 실패 어느 쪽의 로그에도, JDK 로그를 DEBUG 로 낮춰도 남지 않는다. */
@StorageApiTest
@TestPropertySource(properties = ["logging.level.sun=DEBUG"])
@ExtendWith(OutputCaptureExtension::class)
class AssetLogTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val storage: StorageProbe,
) {
    @Test
    fun `logs have no storage credentials or signatures`(output: CapturedOutput) {
        val api = AssetClient(port, jdbc.addUser(passwords, admin = true).openSession(port))
        val channel = newChannel(port, api.session)
        val file = TestFile.png()
        val ready = api.imported(channel, file)
        api.content(ready)
        val pending = api.uploaded(channel, file)

        val real = TestMinio.properties()
        val wrongSecret = TestMinio.properties(secretKey = "${UUID.randomUUID()}")
        val wrongKey = TestMinio.properties(accessKey = "wrong-${UUID.randomUUID()}")
        val closed = StorageProperties("http://127.0.0.1:1", real.region, real.bucket, real.accessKey, real.secretKey)
        listOf(wrongSecret, wrongKey, closed).forEach { properties ->
            S3ObjectStorage(s3Client(properties), properties.bucket).use { broken ->
                storage.during(broken) {
                    assertError(503, "STORAGE_UNAVAILABLE", api.put(pending, file.bytes))
                    assertError(503, "STORAGE_UNAVAILABLE", api.complete(pending))
                    assertError(503, "STORAGE_UNAVAILABLE", api.contentText(ready))
                }
            }
        }

        val log = output.all
        assertTrue("저장소를 쓸 수 없습니다" in log, "실패가 로그에 있어야 한다")
        val secrets = listOf(real, wrongSecret, wrongKey).flatMap { listOf(it.accessKey, it.secretKey) }
        (secrets + listOf("X-Amz-", "AWS4-HMAC", "Signature=")).forEach { assertFalse(it.lowercase() in log.lowercase()) }
    }
}
