package foundry.domainlayer.asset.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.domainlayer.storage.domain.model.TempKey
import foundry.support.AssetClient
import foundry.support.StorageApiTest
import foundry.support.StorageProbe
import foundry.support.TestFile
import foundry.support.TestMinio
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.asset
import foundry.support.count
import foundry.support.newChannel
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.io.InputStream
import java.time.Duration
import java.util.UUID

/** P3-06. 예약 시각을 기다리지 않고 직접 부른다. */
@StorageApiTest
class TempUploadSweeperTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val storage: StorageProbe,
    private val sweeper: TempUploadSweeper,
) {
    private lateinit var api: AssetClient
    private lateinit var channel: UUID
    private val file = TestFile.png()

    @BeforeEach
    fun createChannel() {
        api = AssetClient(port, jdbc.addUser(passwords, admin = true).openSession(port))
        channel = newChannel(port, api.session)
    }

    @Test
    fun `overdue uploads expire after the grace period and lose their files`() {
        val (overdue, recent) = List(2) { api.uploaded(channel, file) }
        // 다시 올려 남은 앞의 임시 파일과, 확정 도중 멈춰 남은 최종 파일이 있다
        assertEquals(204, api.put(overdue, file.bytes).statusCode())
        storage.real.putIfAbsent(FinalKey(channel, overdue, "png"), file.bytes.inputStream(), file.bytes.size.toLong(), "image/png", MINUTE)
        overdueBy(overdue, "61 minutes")
        overdueBy(recent, "59 minutes")

        sweeper.sweep()
        assertEquals("EXPIRED", status(overdue))
        assertEquals(0, TestMinio.uploads(channel, overdue).size)
        assertEquals(1, TestMinio.objects("channels/$channel/assets/$overdue/").size, "최종 파일은 지우지 않는다")
        assertEquals("PENDING", status(recent))
        assertEquals(1, TestMinio.uploads(channel, recent).size)

        assertError(409, "ASSET_STATE_CONFLICT", api.put(overdue, file.bytes))
        assertError(409, "ASSET_STATE_CONFLICT", api.complete(overdue))
    }

    @Test
    fun `finished asset keeps its content and loses only the temporary file`() {
        val (old, recent) = List(2) { api.imported(channel, file) }
        jdbc.sql("UPDATE assets SET ready_at = ready_at - interval '61 minutes' WHERE id = ?").param(old).update()
        jdbc.sql("UPDATE assets SET ready_at = ready_at - interval '59 minutes' WHERE id = ?").param(recent).update()

        sweeper.sweep()
        assertEquals(listOf(0, 1), listOf(old, recent).map { TestMinio.uploads(channel, it).size })
        listOf(old, recent).forEach { assertArrayEquals(file.bytes, api.content(it).body()) }
        assertEquals("READY", status(old))
    }

    @Test
    fun `failed purge is repeated by the next run and then stops`() {
        val (first, second) = List(2) { api.uploaded(channel, file) }
        listOf(first, second).forEach { overdueBy(it, "2 hours") }
        val purged = mutableListOf<UUID>()
        // 첫 주기가 실패한 것에서 끝나도, 다음 주기는 그것을 뒤로 미루고 나머지를 지운다
        val failing = object : ObjectStorage by storage.real {
            override fun deleteUploads(channelId: UUID, assetId: UUID) {
                if (assetId == first) throw StorageUnavailableException("장애")
                storage.real.deleteUploads(channelId, assetId)
            }
        }
        storage.during(failing) { repeat(2) { sweeper.sweep() } }
        assertEquals(listOf("EXPIRED", "EXPIRED"), listOf(first, second).map(::status))
        assertEquals(listOf(1, 0), listOf(first, second).map { TestMinio.uploads(channel, it).size })

        val recording = object : ObjectStorage by storage.real {
            override fun deleteUploads(channelId: UUID, assetId: UUID) {
                if (channelId == channel) purged += assetId
                storage.real.deleteUploads(channelId, assetId)
            }
        }
        storage.during(recording) { repeat(2) { sweeper.sweep() } }
        assertEquals(listOf(first), purged)
        assertEquals(0, TestMinio.uploads(channel, first).size)
        assertEquals(2, jdbc.count("assets WHERE channel_id = ? AND temp_purged_at IS NOT NULL", channel))
    }

    @Test
    fun `sweep stops at the first failure`() {
        List(2) { api.uploaded(channel, file) }.forEach { overdueBy(it, "2 hours") }
        var attempts = 0
        val outage = object : ObjectStorage by storage.real {
            override fun deleteUploads(channelId: UUID, assetId: UUID) {
                attempts++
                throw StorageUnavailableException("장애")
            }
        }
        storage.during(outage) { sweeper.sweep() }
        assertEquals(1, attempts)
    }

    /** 유예보다 오래 걸린 업로드다. 정리가 먼저 끝났으므로 올린 쪽이 자기 파일을 지워야 남지 않는다. */
    @Test
    fun `upload that outlives its asset removes its own file`() {
        val id = api.created(channel, file)
        val slow = object : ObjectStorage by storage.real {
            override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) {
                storage.real.put(key, body, length, timeout)
                overdueBy(id, "2 hours")
                sweeper.sweep()
                // 정리가 목록을 읽은 뒤에 파일이 생긴 경우로 만든다
                storage.real.put(key, file.bytes.inputStream(), length, timeout)
            }
        }
        storage.during(slow) { assertError(409, "ASSET_STATE_CONFLICT", api.put(id, file.bytes)) }
        assertEquals("EXPIRED", status(id))
        assertEquals(0, TestMinio.uploads(channel, id).size)
    }

    /** 최종 파일을 쓰는 동안 만료되면 확정하지 않는다. 최종 파일은 남고 다시 접수해야 한다. */
    @Test
    fun `completion that outlives its asset is refused`() {
        val id = api.uploaded(channel, file)
        val slow = object : ObjectStorage by storage.real {
            override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean =
                storage.real.putIfAbsent(key, body, length, mediaType, timeout).also {
                    overdueBy(id, "2 hours")
                    sweeper.sweep()
                }
        }
        storage.during(slow) { assertError(409, "ASSET_STATE_CONFLICT", api.complete(id)) }
        assertEquals("EXPIRED", status(id))
        assertEquals(0, jdbc.count("audit_log WHERE entity_id = ? AND action = 'ASSET_UPLOAD_COMPLETED'", id))
    }

    private fun overdueBy(id: UUID, interval: String) {
        jdbc.sql("UPDATE assets SET created_at = now() - interval '2 days', expires_at = now() - interval '$interval' WHERE id = ?")
            .param(id).update()
    }

    private fun status(id: UUID) = api.get(id).asset(200)["status"].asString()

    private companion object {
        val MINUTE: Duration = Duration.ofMinutes(1)
    }
}
