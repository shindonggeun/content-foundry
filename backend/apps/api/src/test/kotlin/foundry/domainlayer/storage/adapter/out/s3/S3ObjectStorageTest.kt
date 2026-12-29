package foundry.domainlayer.storage.adapter.out.s3

import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.domainlayer.storage.domain.model.TempKey
import foundry.support.EnabledWithDockerOrOnCi
import foundry.support.TestMinio
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.testcontainers.junit.jupiter.Testcontainers
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.random.Random

/** P0-04 와 어댑터가 기대는 MinIO 의 동작. 앱을 띄우지 않는다. */
@Testcontainers
@EnabledWithDockerOrOnCi
class S3ObjectStorageTest {
    private val storage = TestMinio.storage()
    private val channel = UUID.randomUUID()
    private val asset = UUID.randomUUID()
    private val final = FinalKey(channel, asset, "mp4")
    private val timeout = Duration.ofSeconds(60)

    @Test
    fun `stored bytes come back whole and by range`() {
        val key = TempKey.next(channel, asset)
        val bytes = Random.nextBytes(3 * MIB)
        storage.put(key, bytes.inputStream(), bytes.size.toLong(), timeout)
        assertArrayEquals(bytes, storage.open(key).use { it.readAllBytes() })
        val range = ByteRange(MIB.toLong(), MIB + 9L)
        assertArrayEquals(bytes.copyOfRange(MIB, MIB + 10), storage.open(key, range).use { it.readAllBytes() })
    }

    @Test
    fun `anonymous reads are refused`() {
        putFinal("비공개".toByteArray())
        val request = HttpRequest.newBuilder(URI.create(TestMinio.url(final.value))).build()
        assertEquals(403, HttpClient.newHttpClient().send(request, BodyHandlers.discarding()).statusCode())
    }

    /** 크면 본문을 보내기 전에 거절되고 오류 코드가 비어 온다. */
    @ParameterizedTest
    @ValueSource(ints = [1, 3 * MIB])
    fun `final object is written once`(size: Int) {
        val first = Random.nextBytes(size)
        assertTrue(putFinal(first))
        val stored = TestMinio.objects(final.value).single()

        assertFalse(putFinal(Random.nextBytes(size)))
        assertEquals(stored, TestMinio.objects(final.value).single(), "수정 시각과 ETag 가 그대로다")
        assertArrayEquals(first, storage.open(final).use { it.readAllBytes() })
    }

    /** 연결을 끊지 않으면 MinIO 가 그 키를 잠근 채 기다려 [exists] 가 멈춘다. */
    @ParameterizedTest
    @ValueSource(ints = [0, MIB, 3 * MIB - 1])
    fun `failed body stores nothing and frees the key`(sent: Int) {
        val bytes = Random.nextBytes(3 * MIB)
        assertThrows(StorageUnavailableException::class.java) { putFinal(failingAfter(bytes, sent), bytes.size) }
        val temp = TempKey.next(channel, asset)
        assertThrows(StorageUnavailableException::class.java) {
            storage.put(temp, failingAfter(bytes, sent), bytes.size.toLong(), timeout)
        }
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { assertFalse(storage.exists(final)) }
        assertThrows(ObjectMissingException::class.java) { storage.open(temp) }
        assertTrue(putFinal(bytes))
    }

    /** JDK 연결에는 쓰기 제한 시간이 없다. 본문이 멈춰도 전체 제한 시간에 끝나야 한다. */
    @Test
    fun `stalled body ends at the call timeout`() {
        val stalled = object : InputStream() {
            override fun read(): Int = try {
                CountDownLatch(1).await()
                -1
            } catch (e: InterruptedException) {
                throw IOException(e)
            }
        }
        val body = SequenceInputStream(ByteArrayInputStream(Random.nextBytes(MIB)), stalled)
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            assertThrows(StorageUnavailableException::class.java) {
                storage.putIfAbsent(final, body, 3L * MIB, "video/mp4", Duration.ofSeconds(1))
            }
            assertFalse(storage.exists(final))
        }
    }

    @Test
    fun `only a missing object is reported as missing`() {
        assertFalse(storage.exists(final))
        assertThrows(ObjectMissingException::class.java) { storage.open(final) }
        storage.delete(TempKey.next(channel, asset))

        // 자격이 틀리면 있는지 없는지 모르는 것이다
        putFinal("x".toByteArray())
        val stranger = TestMinio.storage(TestMinio.properties(secretKey = "${UUID.randomUUID()}"))
        val calls = listOf<() -> Any?>(
            { stranger.exists(final) },
            { stranger.open(final) },
            { stranger.delete(TempKey.next(channel, asset)) },
            { stranger.deleteUploads(channel, asset) },
            { stranger.put(TempKey.next(channel, asset), "x".byteInputStream(), 1, timeout) },
            { stranger.putIfAbsent(final, "x".byteInputStream(), 1, "video/mp4", timeout) },
        )
        calls.forEach { assertThrows(StorageUnavailableException::class.java) { it() } }
    }

    @Test
    fun `purge removes only the uploads of one asset`() {
        val other = UUID.randomUUID()
        putFinal("final".toByteArray())
        val kept = TempKey.next(channel, other)
        (List(3) { TempKey.next(channel, asset) } + kept).forEach { storage.put(it, "temp".byteInputStream(), 4, timeout) }

        storage.deleteUploads(channel, asset)
        assertEquals(emptyList<Any>(), TestMinio.uploads(channel, asset))
        assertEquals(listOf(kept.value), TestMinio.uploads(channel, other).map { it.key() })
        assertTrue(storage.exists(final))
        storage.deleteUploads(channel, asset)
    }

    private fun putFinal(bytes: ByteArray): Boolean = putFinal(bytes.inputStream(), bytes.size)

    private fun putFinal(body: InputStream, size: Int): Boolean =
        storage.putIfAbsent(final, body, size.toLong(), "video/mp4", timeout)

    private fun failingAfter(bytes: ByteArray, count: Int): InputStream {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("테스트 실패")
        }
        return SequenceInputStream(ByteArrayInputStream(bytes, 0, count), failing)
    }

    private companion object {
        const val MIB = 1024 * 1024
    }
}
