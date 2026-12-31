package foundry.domainlayer.speech.domain.model

import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import kotlin.math.pow

class WavAudioTest {
    @Test
    fun `가짜 음성의 길이가 미리보기와 같다`() {
        for (text in listOf("😀", "두 초", "에이피아이")) {
            val audio = readWav(FakeSpeech().generateWav(text))
            assertEquals(48_000 to FakeSpeech().durationMs(text), audio.sampleRate to audio.durationMs)
        }
    }

    @Test
    fun `나누어떨어지지 않는 길이는 올림한다`() {
        for ((frames, ms) in listOf(1 to 1, 24 to 1, 25 to 2, 24_000 to 1000, 24_001 to 1001)) {
            assertEquals(ms, readWav(wav(format(rate = 24_000), chunk("data", ByteArray(frames * 2)))).durationMs)
        }
    }

    @Test
    fun `앞뒤의 다른 청크를 건너뛴다`() {
        val audio = readWav(
            wav(chunk("JUNK", ByteArray(3)), format(extra = 2), chunk("LIST", ByteArray(0)), data, chunk("id3 ", ByteArray(5))),
        )
        assertEquals(WavAudio(24_000, 24), audio)
    }

    @Test
    fun `PCM 16비트 모노가 아니면 거절한다`() {
        val formats = mapOf(
            "스테레오" to format(channels = 2), "8비트" to format(bits = 8), "실수" to format(tag = 3),
            "확장 형식" to format(tag = 0xFFFE), "속도 0" to format(rate = 0), "음수 속도" to format(rate = -1),
            "초당 바이트 불일치" to format().also { it[16] = 1 }, "짧은 형식 정보" to chunk("fmt ", ByteArray(14)),
        )
        formats.forEach { (name, format) -> refused(name, wav(format, data)) }
    }

    @Test
    fun `비었거나 순서가 틀린 파일을 거절한다`() {
        refused("빈 파일", ByteArray(0))
        refused("청크 없음", wav())
        refused("데이터 없음", wav(format()))
        refused("빈 데이터", wav(format(), chunk("data", ByteArray(0))))
        refused("홀수 데이터", wav(format(), chunk("data", ByteArray(3))))
        refused("데이터가 먼저", wav(data, format()))
        refused("데이터 둘", wav(format(), data, data))
        refused("형식 둘", wav(format(), format(), data))
        refused("다른 형식", "OggS".toByteArray() + ByteArray(60))
    }

    @Test
    fun `어디서 잘려도 거절한다`() {
        val whole = wav(format(), data)
        for (length in whole.indices) {
            refused("$length 바이트", whole.copyOf(length))
            // RIFF 크기를 실제에 맞춰도 데이터가 모자란다
            if (length >= 8) refused("크기를 고친 $length 바이트", whole.copyOf(length).withInt(4, length - 8))
        }
        refused("뒤에 붙은 바이트", whole + 0)
    }

    @Test
    fun `거짓 크기로 넘치거나 멈추지 않는다`() {
        val whole = wav(format(), data)
        for (size in listOf(-1, -2, -8, Int.MIN_VALUE, Int.MAX_VALUE, Int.MAX_VALUE - 1, 0, 46, 50)) {
            refused("RIFF $size", whole.withInt(4, size))
            refused("data $size", whole.withInt(40, size))
            refused("fmt $size", whole.withInt(16, size))
        }
    }

    /** 낮춘 뒤에도 앞뒤 청크와 길이는 그대로다. 가장 큰 음수는 절댓값이 Short 를 넘는다. */
    @Test
    fun `최대치가 -3dBFS 를 넘으면 전체를 같은 비율로 낮춘다`() {
        for ((loud, limited) in listOf(
            listOf(32_767, -16_384, 0, 1) to listOf(23_197, -11_598, 0, 0),
            listOf(Short.MIN_VALUE.toInt(), 23_198) to listOf(-23_197, 16_422),
            listOf(-23_198, 23_197) to listOf(-23_197, 23_196),
        )) {
            assertArrayEquals(samples(limited), limitPeak(samples(loud)), "$loud")
        }
        assertEquals(MAX_PEAK, (32_768 / 10.0.pow(3 / 20.0)).toInt())
    }

    @Test
    fun `넘지 않으면 바꾸지 않고 조용한 음성을 키우지 않는다`() {
        for (quiet in listOf(listOf(23_197, -23_197), listOf(3, -2), listOf(0, 0))) {
            val source = samples(quiet)
            assertSame(source, limitPeak(source), "$quiet")
        }
        assertThrows(IllegalArgumentException::class.java) { limitPeak(ByteArray(0)) }
    }

    private fun samples(values: List<Int>): ByteArray {
        val body = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { body.putShort(it.toShort()) }
        return wav(chunk("JUNK", ByteArray(3)), format(), chunk("data", body.array()), chunk("LIST", byteArrayOf(127, 127)))
    }

    private val data = chunk("data", ByteArray(48))

    private fun refused(name: String, bytes: ByteArray) {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            assertThrows(IllegalArgumentException::class.java, { readWav(bytes) }, name)
        }
    }

    private fun wav(vararg chunks: ByteArray): ByteArray {
        val body = chunks.fold("WAVE".toByteArray(), ByteArray::plus)
        return "RIFF".toByteArray() + ByteArray(4).withInt(0, body.size) + body
    }

    private fun chunk(tag: String, body: ByteArray) =
        tag.toByteArray() + ByteArray(4).withInt(0, body.size) + body + ByteArray(body.size % 2)

    private fun format(tag: Int = 1, channels: Int = 1, rate: Int = 24_000, bits: Int = 16, extra: Int = 0): ByteArray {
        val frame = channels * bits / 8
        val body = ByteBuffer.allocate(16 + extra).order(ByteOrder.LITTLE_ENDIAN).putShort(tag.toShort())
            .putShort(channels.toShort()).putInt(rate).putInt(rate * frame).putShort(frame.toShort()).putShort(bits.toShort())
        return chunk("fmt ", body.array())
    }

    private fun ByteArray.withInt(at: Int, value: Int) =
        copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(at, value) }
}
