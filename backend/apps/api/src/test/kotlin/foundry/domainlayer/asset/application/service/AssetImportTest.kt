package foundry.domainlayer.asset.application.service

import com.zaxxer.hikari.HikariDataSource
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.domainlayer.storage.domain.model.TempKey
import foundry.support.AssetClient
import foundry.support.StorageApiTest
import foundry.support.StorageProbe
import foundry.support.TestFile
import foundry.support.TestMinio
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.asset
import foundry.support.concurrently
import foundry.support.count
import foundry.support.failingAfter
import foundry.support.header
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.sha256
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.io.InputStream
import java.net.Socket
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 접수, 올리기, 확정. P0-04, P3-01 ~ P3-03 */
@StorageApiTest
class AssetImportTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val storage: StorageProbe,
    private val pool: HikariDataSource,
) {
    private lateinit var owner: TestUser
    private lateinit var api: AssetClient
    private lateinit var channel: UUID
    private val file = TestFile.mp4()

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        api = AssetClient(port, owner.openSession(port))
        channel = newChannel(port, api.session)
    }

    @Test
    fun `imported file, its row and its object agree`() {
        val response = api.create(channel, file)
        val created = response.asset(201)
        val id = UUID.fromString(created["assetId"].asString())
        assertEquals("/api/v1/assets/$id", response.header("Location"))
        assertEquals(
            listOf("PENDING", "MANUAL_IMPORT", "REVIEW_REQUIRED", "$channel", "/api/v1/assets/$id/content"),
            listOf("status", "sourceMode", "rightsStatus", "channelId", "uploadUrl").map { created[it].asString() },
        )
        assertTrue(!created["uploaded"].asBoolean() && created["contentUrl"].isNull && created["readyAt"].isNull)

        assertEquals(204, api.put(id, file.bytes).statusCode())
        assertTrue(api.get(id).asset(200)["uploaded"].asBoolean())
        assertEquals(1, TestMinio.uploads(channel, id).size)
        assertEquals(emptyList<Any>(), finals(id), "확정 전에는 최종 위치에 없다")

        val ready = api.complete(id).asset(200)
        assertEquals(ready, api.get(id).asset(200))
        assertEquals("READY", ready["status"].asString())
        assertEquals("/api/v1/assets/$id/content", ready["contentUrl"].asString())
        assertTrue(ready["uploadUrl"].isNull && ready["readyAt"].isString)

        val key = FinalKey(channel, id, "mp4")
        val stored = storage.real.open(key).use { it.readAllBytes() }
        val row = jdbc.sql("SELECT object_key, sha256, size_bytes FROM assets WHERE id = ?").param(id).query().singleRow()
        assertEquals(mapOf("object_key" to key.value, "sha256" to sha256(stored), "size_bytes" to stored.size.toLong()), row)
        assertEquals(file.sha256, sha256(stored))
        assertEquals(1, audits(id, "ASSET_UPLOAD_REQUESTED"))
    }

    @Test
    fun `same create request makes one asset`() {
        val key = randomKey()
        val (first, again) = List(2) { api.create(channel, file, key) }
        assertEquals(first.asset(201), again.asset(201))
        assertEquals(first.header("Location"), again.header("Location"))
        assertEquals(1, jdbc.count("assets WHERE channel_id = ?", channel))
        assertError(409, "IDEMPOTENCY_CONFLICT", api.create(channel, file, key, mapOf("sourceNote" to "다른 메모")))
        api.create(channel, file).asset(201)
        assertEquals(2, jdbc.count("assets WHERE channel_id = ?", channel))
    }

    @Test
    fun `refused create leaves nothing`() {
        val wrong = mapOf(
            mapOf("mediaType" to "image/svg+xml", "kind" to "IMAGE", "durationMs" to null) to "/mediaType",
            mapOf("sizeBytes" to 512L * 1024 * 1024 + 1) to "/sizeBytes",
            mapOf("durationMs" to null) to "/durationMs",
        )
        wrong.forEach { (changes, path) ->
            assertError(422, "UNPROCESSABLE_REQUEST", api.create(channel, file, changes = changes), path)
        }
        jdbc.whileFailing("INSERT", "audit_log", "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", api.create(channel, file))
        }
        assertEquals(0, jdbc.count("assets WHERE channel_id = ?", channel))
        assertEquals(0, jdbc.count("idempotent_requests WHERE channel_id = ?", channel))
    }

    /** P3-02 */
    @Test
    fun `content that differs from the declared values is never stored`() {
        val changed = file.bytes.copyOf().also { it[it.size - 1]++ }
        val html = "<!DOCTYPE html>".toByteArray() + ByteArray(file.bytes.size - 15)
        val id = api.created(channel, file)
        assertError(422, "UNPROCESSABLE_REQUEST", api.put(id, changed), "/sha256")
        assertError(422, "UNPROCESSABLE_REQUEST", api.put(id, html), "/mediaType")
        assertError(422, "UNPROCESSABLE_REQUEST", api.put(id, file.bytes + 0), "/sizeBytes")
        assertError(422, "UNPROCESSABLE_REQUEST", api.put(id, file.bytes.copyOf(100)), "/sizeBytes")
        assertError(400, "VALIDATION_FAILED", api.put(id, ByteArray(0)), "Content-Length")

        assertEquals(emptyList<Any>(), TestMinio.uploads(channel, id) + finals(id))
        assertError(409, "ASSET_STATE_CONFLICT", api.complete(id))
        assertEquals(false, api.get(id).asset(200)["uploaded"].asBoolean())
        // 거절된 뒤에도 바로 고쳐 올릴 수 있다
        assertEquals(204, api.put(id, file.bytes).statusCode())
        api.complete(id).asset(200)
    }

    @Test
    fun `interrupted upload stores nothing and can be repeated`() {
        val id = api.created(channel, file)
        val ended = CountDownLatch(1)
        val watching = object : ObjectStorage by storage.real {
            override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) = try {
                storage.real.put(key, body, length, timeout)
            } finally {
                ended.countDown()
            }
        }
        storage.during(watching) {
            sendHalf(id)
            assertTrue(ended.await(30, TimeUnit.SECONDS))
        }
        assertEquals(emptyList<Any>(), TestMinio.uploads(channel, id))
        assertEquals(204, api.put(id, file.bytes).statusCode())
        api.complete(id).asset(200)
        assertEquals(1, TestMinio.uploads(channel, id).size)
    }

    private fun sendHalf(id: UUID) {
        Socket("127.0.0.1", port).use { socket ->
            val head = listOf(
                "PUT /api/v1/assets/$id/content HTTP/1.1", "Host: 127.0.0.1", "Cookie: ${api.session.cookie}",
                "X-CSRF-Token: ${api.session.csrfToken}", "Content-Length: ${file.bytes.size}", "", "",
            )
            socket.getOutputStream().write(head.joinToString("\r\n").toByteArray())
            socket.getOutputStream().write(file.bytes, 0, file.bytes.size / 2)
        }
    }

    /** 임시 파일은 저장됐는데 응답을 잃거나 DB 에 적지 못했다. 다시 올리면 새 위치에 저장하고 확정한다. */
    @Test
    fun `failure after the temporary object is repaired by another upload`() {
        val id = api.created(channel, file)
        val losing = object : ObjectStorage by storage.real {
            override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) {
                storage.real.put(key, body, length, timeout)
                throw StorageUnavailableException("응답 유실")
            }
        }
        storage.during(losing) { assertError(503, "STORAGE_UNAVAILABLE", api.put(id, file.bytes)) }
        jdbc.whileFailing("UPDATE", "assets", "NEW.temp_key IS NOT NULL AND NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", api.put(id, file.bytes))
        }
        assertEquals(2, TestMinio.uploads(channel, id).size)
        assertEquals(false, api.get(id).asset(200)["uploaded"].asBoolean())
        assertError(409, "ASSET_STATE_CONFLICT", api.complete(id))

        assertEquals(204, api.put(id, file.bytes).statusCode())
        api.complete(id).asset(200)
        assertCompletedOnce(id)
    }

    @Test
    fun `finished asset takes no more uploads`() {
        val id = api.imported(channel, file)
        val before = finals(id)
        assertError(409, "ASSET_STATE_CONFLICT", api.put(id, file.bytes))
        assertEquals(before, finals(id))
        assertEquals(1, TestMinio.uploads(channel, id).size)
    }

    /** P3-01 */
    @Test
    fun `repeated completion returns the same asset`() {
        val id = api.uploaded(channel, file)
        val key = randomKey()
        val first = api.complete(id, key)
        first.asset(200)
        val stored = finals(id)
        val calls = storage.calls.get()

        assertEquals(first.body(), api.complete(id, key).body())
        assertEquals(first.body(), api.complete(id).body(), "다른 키도 같은 결과다")
        assertEquals(calls, storage.calls.get(), "저장소를 다시 부르지 않는다")
        assertCompletedOnce(id)
        assertEquals(stored, finals(id))
    }

    /** P3-01. 동시에 하나만 옮기고 나머지는 503 이다. 다시 보내면 같은 응답을 받는다. */
    @ParameterizedTest
    @CsvSource("true", "false")
    fun `concurrent completions finish one asset`(sameKey: Boolean) {
        val id = api.uploaded(channel, file)
        val keys = List(6) { randomKey() }.let { keys -> if (sameKey) keys.map { keys[0] } else keys }
        val responses = concurrently(6) { api.complete(id, keys[it]) }
        responses.filter { it.statusCode() != 200 }.forEach {
            assertError(503, "STORAGE_UNAVAILABLE", it)
            assertEquals("5", it.header("Retry-After"))
        }
        val stored = finals(id)
        val bodies = keys.map { api.complete(id, it) } + responses.filter { it.statusCode() == 200 }
        assertEquals(1, bodies.map { it.asset(200) }.toSet().size)
        assertCompletedOnce(id)
        assertEquals(stored, finals(id))
    }

    /** 허가 없이 두 프로세스가 함께 확정하는 경우다. 최종 위치가 비었다고 본 뒤 다른 쪽이 먼저 끝낸다. */
    @Test
    fun `completion that loses the race keeps the first object`() {
        val id = api.uploaded(channel, file)
        val slow = object : ObjectStorage by storage.real {
            override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean {
                assertEquals(0, pool.hikariPoolMXBean.activeConnections, "옮기는 동안 DB 연결을 잡지 않는다")
                assertTrue(storage.real.putIfAbsent(key, file.bytes.inputStream(), length, mediaType, timeout))
                return storage.real.putIfAbsent(key, body, length, mediaType, timeout)
            }
        }
        storage.during(slow) { api.complete(id).asset(200) }
        assertCompletedOnce(id)
        assertEquals(1, finals(id).size)
    }

    @Test
    fun `key used for another asset is refused before any transfer`() {
        val (first, second) = List(2) { api.uploaded(channel, file) }
        val key = randomKey()
        api.complete(first, key).asset(200)
        val calls = storage.calls.get()
        assertError(409, "IDEMPOTENCY_CONFLICT", api.complete(second, key))
        assertEquals(calls, storage.calls.get())
        assertEquals("PENDING", api.get(second).asset(200)["status"].asString())
    }

    /** P3-03. 최종 object 를 쓴 뒤 DB 가 실패하거나 프로세스가 죽은 상태다. */
    @ParameterizedTest
    @CsvSource(
        "UPDATE, assets, NEW.status = 'READY' AND NEW.channel_id",
        "INSERT, audit_log, NEW.action = 'ASSET_UPLOAD_COMPLETED' AND NEW.channel_id",
        "UPDATE, idempotent_requests, NEW.channel_id",
    )
    fun `failure after the final object converges on retry`(event: String, table: String, condition: String) {
        val id = api.uploaded(channel, file)
        val key = randomKey()
        jdbc.whileFailing(event, table, "$condition = '$channel'") {
            assertError(500, "INTERNAL_ERROR", api.complete(id, key))
        }
        val stored = finals(id)
        assertEquals(1, stored.size)
        assertEquals("PENDING", api.get(id).asset(200)["status"].asString())
        assertEquals(0, jdbc.count("idempotent_requests WHERE channel_id = ? AND operation = 'completeAssetUpload'", channel))

        api.complete(id, key).asset(200)
        assertCompletedOnce(id)
        assertEquals(stored, finals(id), "덮어쓰지 않는다")
    }

    /** P3-03. 저장은 됐는데 응답을 잃으면 같은 요청에서 확인하고 끝낸다. */
    @Test
    fun `lost response of the final write is checked in the same request`() {
        val id = api.uploaded(channel, file)
        val losing = object : ObjectStorage by storage.real {
            override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean {
                storage.real.putIfAbsent(key, body, length, mediaType, timeout)
                throw StorageUnavailableException("응답 유실")
            }
        }
        storage.during(losing) { api.complete(id).asset(200) }
        assertCompletedOnce(id)
    }

    @Test
    fun `storage outage during completion can be retried`() {
        val id = api.uploaded(channel, file)
        val key = randomKey()
        val outages = listOf(
            object : ObjectStorage by storage.real {
                override fun exists(key: FinalKey) = throw StorageUnavailableException("장애")
            },
            object : ObjectStorage by storage.real {
                override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration) =
                    throw StorageUnavailableException("장애")
            },
            // 임시 파일을 읽다가 끊긴다
            object : ObjectStorage by storage.real {
                override fun open(key: ObjectKey, range: ByteRange?) =
                    failingAfter(storage.real.open(key, range), 100_000)
            },
        )
        outages.forEach { outage ->
            storage.during(outage) { assertError(503, "STORAGE_UNAVAILABLE", api.complete(id, key)) }
            assertEquals(emptyList<Any>(), finals(id))
        }
        api.complete(id, key).asset(200)
        assertCompletedOnce(id)
    }

    /** P3-03 */
    @Test
    fun `different content at the final key is never replaced or accepted`() {
        val id = api.uploaded(channel, file)
        val other = TestFile.mp4()
        storage.real.putIfAbsent(FinalKey(channel, id, "mp4"), other.bytes.inputStream(), other.bytes.size.toLong(), "video/mp4", MINUTE)
        val stored = finals(id)

        assertError(409, "ASSET_STATE_CONFLICT", api.complete(id))
        assertEquals("PENDING", api.get(id).asset(200)["status"].asString())
        assertEquals(stored, finals(id))
        assertEquals(0, audits(id, "ASSET_UPLOAD_COMPLETED"))
    }

    @Test
    fun `damaged or missing upload is not finalized`() {
        val id = api.uploaded(channel, file)
        val temp = TempKey(TestMinio.uploads(channel, id).single().key())
        storage.real.put(temp, TestFile.mp4().bytes.inputStream(), file.bytes.size.toLong(), MINUTE)
        assertError(409, "ASSET_STATE_CONFLICT", api.complete(id))
        storage.real.delete(temp)
        assertError(409, "ASSET_STATE_CONFLICT", api.complete(id))
        assertEquals(emptyList<Any>(), finals(id))

        assertEquals(204, api.put(id, file.bytes).statusCode())
        api.complete(id).asset(200)
    }

    @Test
    fun `overdue upload is refused before the sweeper runs`() {
        val (empty, uploaded) = api.created(channel, file) to api.uploaded(channel, file)
        jdbc.sql("UPDATE assets SET created_at = now() - interval '2 days', expires_at = now() WHERE channel_id = ?")
            .param(channel).update()
        assertError(409, "ASSET_STATE_CONFLICT", api.put(empty, file.bytes))
        assertError(409, "ASSET_STATE_CONFLICT", api.complete(uploaded))
        assertEquals(emptyList<Any>(), finals(uploaded))
    }

    @Test
    fun `upload that ends after the deadline is refused and removed`() {
        val id = api.created(channel, file)
        val slow = object : ObjectStorage by storage.real {
            override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) {
                storage.real.put(key, body, length, timeout)
                jdbc.sql("UPDATE assets SET created_at = now() - interval '2 days', expires_at = now() WHERE id = ?")
                    .param(id).update()
            }
        }
        storage.during(slow) { assertError(409, "ASSET_STATE_CONFLICT", api.put(id, file.bytes)) }
        assertEquals(false, api.get(id).asset(200)["uploaded"].asBoolean())
        assertEquals(emptyList<Any>(), TestMinio.uploads(channel, id))
    }

    /** 동시에 올리기 2, 확정 1 이다. */
    @Test
    fun `transfers over the limit are refused at once`() {
        val pending = List(3) { api.created(channel, file) }
        val (started, release) = CountDownLatch(2) to CountDownLatch(1)
        val blocking = object : ObjectStorage by storage.real {
            override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) {
                started.countDown()
                release.await(30, TimeUnit.SECONDS)
                storage.real.put(key, body, length, timeout)
            }
        }
        Executors.newFixedThreadPool(2).use { threads ->
            val running = storage.during(blocking) {
                val running = pending.take(2).map { threads.submit<Int> { api.put(it, file.bytes).statusCode() } }
                assertTrue(started.await(30, TimeUnit.SECONDS))
                assertEquals(0, pool.hikariPoolMXBean.activeConnections)
                val refused = api.put(pending[2], file.bytes)
                assertError(503, "STORAGE_UNAVAILABLE", refused)
                assertEquals("5", refused.header("Retry-After"))
                release.countDown()
                running
            }
            assertEquals(listOf(204, 204), running.map { it.get() })
        }
        assertEquals(204, api.put(pending[2], file.bytes).statusCode())
    }

    /** 옮기는 데 몇 분이 걸릴 수 있어 끝난 뒤에 권한을 다시 본다. */
    @Test
    fun `permission lost during the transfer stops the completion`() {
        val id = api.uploaded(channel, file)
        val demoting = object : ObjectStorage by storage.real {
            override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean =
                storage.real.putIfAbsent(key, body, length, mediaType, timeout).also {
                    jdbc.sql("UPDATE channel_members SET role = 'VIEWER' WHERE channel_id = ?").param(channel).update()
                }
        }
        storage.during(demoting) { assertError(403, "CHANNEL_ACCESS_DENIED", api.complete(id)) }
        assertEquals("PENDING", api.get(id).asset(200)["status"].asString())
        assertEquals(0, audits(id, "ASSET_UPLOAD_COMPLETED"))
    }

    @Test
    fun `completion body is ignored`() {
        val id = api.uploaded(channel, file)
        val headers = arrayOf(*api.session.headers, "Idempotency-Key", randomKey())
        val path = "/api/v1/assets/$id/complete"
        val first = request(port, "POST", path, *headers, body = """{"force":true}""")
        first.asset(200)
        assertEquals(first.body(), request(port, "POST", path, *headers).body())
    }

    private fun finals(id: UUID) = TestMinio.objects("channels/$channel/assets/$id/")

    private fun audits(id: UUID, action: String) =
        jdbc.count("audit_log WHERE entity_type = 'ASSET' AND entity_id = ? AND action = ?", id, action)

    private fun assertCompletedOnce(id: UUID) {
        assertEquals(1, jdbc.count("assets WHERE id = ? AND status = 'READY'", id))
        assertEquals(1, audits(id, "ASSET_UPLOAD_COMPLETED"))
    }

    private companion object {
        val MINUTE: Duration = Duration.ofMinutes(1)
    }
}
