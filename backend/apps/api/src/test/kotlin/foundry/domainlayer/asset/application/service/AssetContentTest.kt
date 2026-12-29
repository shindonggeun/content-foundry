package foundry.domainlayer.asset.application.service

import com.zaxxer.hikari.HikariDataSource
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.TempKey
import foundry.support.AssetClient
import foundry.support.StorageApiTest
import foundry.support.StorageProbe
import foundry.support.TestFile
import foundry.support.TestMinio
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.asset
import foundry.support.failingAfter
import foundry.support.header
import foundry.support.newChannel
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.io.FilterInputStream
import java.io.InputStream
import java.net.Socket
import java.net.http.HttpClient
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 미리보기와 내려받기. P3-05 */
@StorageApiTest
@ExtendWith(OutputCaptureExtension::class)
class AssetContentTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val storage: StorageProbe,
    private val pool: HikariDataSource,
) {
    private lateinit var api: AssetClient
    private lateinit var channel: UUID
    private val file = TestFile.mp4()

    @BeforeEach
    fun createChannel() {
        api = AssetClient(port, jdbc.addUser(passwords, admin = true).openSession(port))
        channel = newChannel(port, api.session)
    }

    @Test
    fun `whole file has its type, length and protective headers`() {
        val id = api.imported(channel, file)
        val response = api.content(id)
        assertEquals(200, response.statusCode())
        assertArrayEquals(file.bytes, response.body())
        val expected = mapOf(
            "Content-Type" to "video/mp4",
            "Content-Length" to "${file.bytes.size}",
            "Accept-Ranges" to "bytes",
            "ETag" to "\"${file.sha256}\"",
            "Cache-Control" to "private, no-store",
            "Content-Security-Policy" to "sandbox; default-src 'none'",
            "Cross-Origin-Resource-Policy" to "same-origin",
            "Content-Disposition" to "inline; filename=\"$id.mp4\"",
            "X-Content-Type-Options" to "nosniff",
            "Content-Range" to null,
        )
        assertEquals(expected, expected.mapValues { response.header(it.key) })

        // HEAD 는 같은 헤더를 주고 저장소를 부르지 않는다. Range 는 GET 에만 뜻이 있다
        val calls = storage.calls.get()
        val head = api.content(id, "Range", "bytes=0-1", method = "HEAD")
        assertEquals(200, head.statusCode())
        assertEquals(expected, expected.mapValues { head.header(it.key) })
        assertEquals(calls, storage.calls.get())
    }

    @ParameterizedTest
    @CsvSource(
        "bytes=0-99, 0, 99",
        "bytes=299999-, 299999, 299999",
        "bytes=-100000, 200000, 299999",
        "bytes=100000-999999, 100000, 299999",
    )
    fun `range returns only that part`(range: String, first: Int, last: Int) {
        val id = api.imported(channel, file)
        val response = api.content(id, "Range", range, "If-Range", "\"${file.sha256}\"")
        assertEquals(206, response.statusCode())
        assertEquals("bytes $first-$last/${file.bytes.size}", response.header("Content-Range"))
        assertEquals("${last - first + 1}", response.header("Content-Length"))
        assertArrayEquals(file.bytes.copyOfRange(first, last + 1), response.body())
    }

    @Test
    fun `unusable ranges get the whole file or 416`() {
        val id = api.imported(channel, file)
        listOf(
            arrayOf("Range", "bytes=0-1,5-6"),
            arrayOf("Range", "bytes=9-1"),
            arrayOf("Range", "bytes=0-1", "If-Range", "\"other\""),
        ).forEach {
            val response = api.content(id, *it)
            assertEquals(200, response.statusCode())
            assertArrayEquals(file.bytes, response.body())
        }
        val outside = api.contentText(id, "Range", "bytes=300000-")
        assertError(416, "RANGE_NOT_SATISFIABLE", outside)
        assertEquals("bytes */300000", outside.header("Content-Range"))
    }

    @Test
    fun `only media opens in the browser`() {
        val (png, srt) = api.imported(channel, TestFile.png()) to api.imported(channel, TestFile.srt())
        assertEquals("inline; filename=\"$png.png\"", api.content(png).header("Content-Disposition"))
        assertEquals("attachment; filename=\"$srt.srt\"", api.content(srt).header("Content-Disposition"))
        listOf("?download", "?download=1").forEach {
            assertEquals("attachment; filename=\"$png.png\"", api.content(png, query = it).header("Content-Disposition"))
        }
    }

    @Test
    fun `content exists only after completion`() {
        val id = api.uploaded(channel, file)
        assertError(404, "RESOURCE_NOT_FOUND", api.contentText(id))
        jdbc.sql("UPDATE assets SET status = 'EXPIRED' WHERE id = ?").param(id).update()
        assertError(404, "RESOURCE_NOT_FOUND", api.contentText(id))
    }

    @Test
    fun `storage failure before the first byte is a clean error`() {
        val id = api.imported(channel, file)
        val response = storage.during(reading { failingAfter(it, 0) }) { api.contentText(id, "Range", "bytes=0-9") }
        assertError(503, "STORAGE_UNAVAILABLE", response)
        assertEquals("application/json", response.header("Content-Type"))
        assertEquals("5", response.header("Retry-After"))
        listOf("ETag", "Content-Disposition", "Content-Range").forEach { assertEquals(null, response.header(it), it) }
    }

    /** 확정한 파일이 사라진 것은 잠깐의 장애가 아니다. */
    @Test
    fun `lost object is a server error that hides its key`() {
        val id = api.imported(channel, file)
        val missing = TempKey.next(channel, id)
        val lost = object : ObjectStorage by storage.real {
            override fun open(key: ObjectKey, range: ByteRange?) = storage.real.open(missing, range)
        }
        val response = storage.during(lost) { api.contentText(id) }
        assertError(500, "INTERNAL_ERROR", response)
        assertFalse(missing.value in response.body())
    }

    /** 잘린 응답 뒤에 오류 JSON 이 붙거나 연결이 열린 채 남으면, 브라우저가 깨진 영상을 정상으로 본다. */
    @Test
    fun `storage failure in the middle cuts the connection without an error body`(output: CapturedOutput) {
        val id = api.imported(channel, file)
        val received = storage.during(reading { failingAfter(it, 100_000) }) {
            openContent(id).use { socket ->
                // 서버가 연결을 끊지 않으면 여기서 시간 초과로 실패한다
                socket.soTimeout = 10_000
                socket.getInputStream().readAllBytes()
            }
        }
        val (head, body) = split(received)
        assertTrue(head.startsWith("HTTP/1.1 200 "), head)
        assertTrue("Content-Length: ${file.bytes.size}" in head, head)
        assertTrue(body.size in 1..<file.bytes.size, "${body.size}")
        assertArrayEquals(file.bytes.copyOf(body.size), body)
        assertTrue("파일을 끝까지 보내지 못했습니다: $id" in output.out)
        // 다음 요청은 정상이다
        assertArrayEquals(file.bytes, api.content(id).body())
    }

    @Test
    fun `client that leaves early is not an error`(output: CapturedOutput) {
        val large = TestFile.mp4(8 * 1024 * 1024)
        val id = api.imported(channel, large)
        val closed = CountDownLatch(1)
        val watching = reading {
            object : FilterInputStream(it) {
                override fun close() {
                    super.close()
                    closed.countDown()
                }
            }
        }
        storage.during(watching) {
            openContent(id).use { it.getInputStream().readNBytes(1000) }
            assertTrue(closed.await(30, TimeUnit.SECONDS), "저장소 연결을 놓아야 한다")
        }
        assertArrayEquals(large.bytes, api.content(id).body())
        assertFalse(" ERROR " in output.out, output.out)
    }

    /** 멈춘 재생이 DB 연결을 잡으면 연결 풀(4)이 바로 바닥난다. */
    @Test
    fun `slow downloads hold no database connection and are limited`() {
        val id = api.imported(channel, file)
        val (started, release) = CountDownLatch(16) to CountDownLatch(1)
        val blocking = reading {
            started.countDown()
            release.await(60, TimeUnit.SECONDS)
            it
        }
        Executors.newFixedThreadPool(16).use { threads ->
            val running = storage.during(blocking) {
                val running = List(16) { threads.submit<HttpResponse<ByteArray>> { api.content(id) } }
                assertTrue(started.await(30, TimeUnit.SECONDS))
                assertEquals(0, pool.hikariPoolMXBean.activeConnections)
                api.get(id).asset(200)
                val refused = api.contentText(id)
                assertError(503, "STORAGE_UNAVAILABLE", refused)
                assertEquals("5", refused.header("Retry-After"))
                release.countDown()
                running
            }
            running.forEach { assertArrayEquals(file.bytes, it.get().body()) }
        }
        assertEquals(200, api.content(id).statusCode())
    }

    /** 받을 수 있는 가장 큰 파일(512MiB)이다. 어디서든 전체를 메모리에 올리면 heap 상한에서 실패한다. */
    @Test
    fun `largest file passes through a heap smaller than the file`() {
        val size = 512L * 1024 * 1024
        assertTrue(Runtime.getRuntime().maxMemory() <= size, "heap 상한이 파일보다 커서 확인이 되지 않는다")
        val sha256 = generated(size).sha256()
        val id = UUID.fromString(
            api.create(channel, file, changes = mapOf("sizeBytes" to size, "sha256" to sha256)).asset(201)["assetId"].asString(),
        )
        val client = HttpClient.newHttpClient()
        val body = BodyPublishers.fromPublisher(BodyPublishers.ofInputStream { generated(size) }, size)
        assertEquals(204, client.send(api.put(id).PUT(body).build(), BodyHandlers.discarding()).statusCode())
        api.complete(id).asset(200)

        val response = client.send(api.contentRequest(id), BodyHandlers.ofInputStream())
        assertEquals("$size", response.header("Content-Length"))
        assertEquals(sha256, response.body().sha256())
        storage.real.deleteUploads(channel, id)
        assertEquals(listOf(size), TestMinio.objects("channels/$channel/assets/$id/").map { it.size() })
    }

    private fun reading(change: (InputStream) -> InputStream) = object : ObjectStorage by storage.real {
        override fun open(key: ObjectKey, range: ByteRange?) = change(storage.real.open(key, range))
    }

    private fun openContent(id: UUID): Socket = Socket("127.0.0.1", port).apply {
        val head = listOf("GET /api/v1/assets/$id/content HTTP/1.1", "Host: 127.0.0.1", "Cookie: ${api.session.cookie}", "", "")
        getOutputStream().write(head.joinToString("\r\n").toByteArray())
    }

    private fun split(response: ByteArray): Pair<String, ByteArray> {
        val end = response.toString(Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 4
        return response.copyOf(end).toString(Charsets.ISO_8859_1) to response.copyOfRange(end, response.size)
    }

    /** MP4 시작 바이트 뒤에 위치마다 다른 바이트를 채운다. */
    private fun generated(size: Long) = object : InputStream() {
        private val head = file.bytes.copyOf(64 * 1024)
        private var position = 0L

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position == size) return -1
            val at = (position % head.size).toInt()
            val count = minOf(length.toLong(), (head.size - at).toLong(), size - position).toInt()
            head.copyInto(buffer, offset, at, at + count)
            position += count
            // 다음 덩어리는 다르게 만든다. 순서가 바뀌면 해시가 달라진다
            if (at + count == head.size) head[head.size - 1 - (position / head.size % 4096).toInt()]++
            return count
        }
    }

    private fun InputStream.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(this, digest).use { source ->
            val buffer = ByteArray(64 * 1024)
            while (source.read(buffer) >= 0) Unit
        }
        return HexFormat.of().formatHex(digest.digest())
    }
}
