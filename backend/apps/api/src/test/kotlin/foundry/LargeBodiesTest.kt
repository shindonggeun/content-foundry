package foundry

import foundry.api.InvalidRequestException
import foundry.api.readLargeBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.IOException
import java.io.InputStream
import java.time.Duration

/** 큰 본문을 받는 경로가 함께 쓰는 읽기. 자리와 크기는 경로의 테스트가 본다. */
class LargeBodiesTest {
    /** 읽기 제한은 받을 때마다 새로 시작하므로, 한 바이트씩 계속 오는 본문은 전체 시간으로 끊는다. */
    @Test
    fun `slow or broken body is a bad request`() {
        val slow = object : InputStream() {
            private var left = 200

            override fun read() = error("쓰지 않는다")

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (left-- == 0) return -1
                Thread.sleep(5)
                buffer[offset] = ' '.code.toByte()
                return 1
            }
        }
        val broken = object : InputStream() {
            override fun read() = throw IOException("Connection reset")
        }
        listOf(slow to Duration.ofMillis(50), broken to Duration.ofMinutes(1)).forEach { (body, limit) ->
            val refused = assertThrows(InvalidRequestException::class.java) { readLargeBody(body, limit) }.details.single()
            assertEquals("" to "본문이 제한 시간 안에 모두 오지 않았습니다", refused.path to refused.reason)
        }
    }
}
