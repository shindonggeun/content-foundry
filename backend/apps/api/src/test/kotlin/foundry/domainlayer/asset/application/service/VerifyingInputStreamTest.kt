package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.service.VerifyingInputStream.Fault
import foundry.support.sha256
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import kotlin.random.Random

/** 틀린 본문은 받는 쪽이 끝까지 받지 못한다. 그래야 저장소가 그 파일을 저장하지 않는다. */
class VerifyingInputStreamTest {
    private val bytes = Random.nextBytes(100_000)

    @ParameterizedTest
    @ValueSource(ints = [1, 7, 99_999, 100_000, 200_000])
    fun `matching body passes unchanged`(chunk: Int) {
        val stream = verifying(bytes.inputStream())
        val received = ByteArrayOutputStream().also { stream.pump(it, chunk) }
        assertArrayEquals(bytes, received.toByteArray())
        assertEquals(-1, stream.read())
        assertEquals(null, stream.fault)
        assertArrayEquals(bytes, verifying(bytes.inputStream()).let { stream -> ByteArray(bytes.size) { stream.read().toByte() } })
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 7, 99_999, 100_000, 200_000])
    fun `wrong body fails before its last byte is handed out`(chunk: Int) {
        val changed = bytes.copyOf().also { it[0]++ }
        assertFails(Fault.HASH, changed.inputStream(), chunk)
        assertFails(Fault.SHORT, bytes.inputStream(0, bytes.size - 1), chunk)
        assertFails(Fault.LONG, (bytes + 0).inputStream(), chunk)
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("테스트 실패")
        }
        assertFails(Fault.SOURCE, SequenceInputStream(bytes.inputStream(0, bytes.size - 1), broken), chunk)
        // 모두 읽었지만 끝인지 확인하지 못했다
        assertFails(Fault.SOURCE, SequenceInputStream(bytes.inputStream(), broken), chunk)
    }

    @Test
    fun `failed stream stays failed`() {
        val stream = VerifyingInputStream("ab".byteInputStream(), 1, sha256("a".toByteArray()))
        repeat(2) { assertThrows(IOException::class.java) { stream.read() } }
    }

    private fun assertFails(fault: Fault, source: InputStream, chunk: Int) {
        val stream = verifying(source)
        val received = ByteArrayOutputStream()
        assertThrows(IOException::class.java) { stream.pump(received, chunk) }
        assertEquals(fault, stream.fault)
        assertTrue(received.size() < bytes.size, "$fault ${received.size()}")
    }

    private fun verifying(source: InputStream) = VerifyingInputStream(source, bytes.size.toLong(), sha256(bytes))

    private fun InputStream.pump(target: ByteArrayOutputStream, chunk: Int) {
        val buffer = ByteArray(chunk)
        while (true) {
            val count = read(buffer)
            if (count < 0) return
            target.write(buffer, 0, count)
        }
    }
}
