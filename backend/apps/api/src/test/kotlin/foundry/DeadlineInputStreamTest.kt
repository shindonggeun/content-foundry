package foundry

import foundry.application.asset.DeadlineInputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Duration

class DeadlineInputStreamTest {
    private val bytes = ByteArray(100) { it.toByte() }

    @Test
    fun `source passes through before the deadline`() {
        assertArrayEquals(bytes, DeadlineInputStream(bytes.inputStream(), Duration.ofMinutes(1)).readAllBytes())
    }

    @Test
    fun `reads fail after the deadline`() {
        val late = DeadlineInputStream(bytes.inputStream(), Duration.ofMillis(1))
        Thread.sleep(20)
        assertThrows(IOException::class.java) { late.read() }
        assertThrows(IOException::class.java) { late.read(ByteArray(10), 0, 10) }
    }
}
