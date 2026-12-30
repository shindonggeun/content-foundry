package foundry.domainlayer.speech.adapter.out.fake

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

class FakeSpeechTest {
    private val speech = FakeSpeech()

    @Test
    fun `WAV를 디코딩하면 미리보기와 같은 길이의 무음 PCM이 나온다`() {
        for ((text, expectedMs) in listOf("😀" to 300, "두 초" to 500, "에이피아이" to 700)) {
            val wav = speech.generateWav(text)
            assertEquals(expectedMs, speech.durationMs(text))
            assertEquals(AudioFileFormat.Type.WAVE, AudioSystem.getAudioFileFormat(wav.inputStream()).type)
            AudioSystem.getAudioInputStream(wav.inputStream()).use { audio ->
                val format = audio.format
                assertEquals(AudioFormat.Encoding.PCM_SIGNED, format.encoding)
                assertEquals(48_000f, format.sampleRate)
                assertEquals(1, format.channels)
                assertEquals(16, format.sampleSizeInBits)
                assertEquals(2, format.frameSize)
                assertFalse(format.isBigEndian)
                val pcm = audio.readAllBytes()
                val expectedSamples = expectedMs * 48L
                assertEquals(expectedSamples, audio.frameLength)
                assertEquals(expectedSamples * format.frameSize, pcm.size.toLong())
                assertTrue(pcm.all { it == 0.toByte() })
            }
        }
    }

    @Test
    fun `같은 입력은 매번 독립된 배열에 동일한 바이트를 만든다`() {
        val first = speech.generateWav("한 줄")
        val second = speech.generateWav("한 줄")
        assertArrayEquals(first, second)
        first.fill(1)
        assertArrayEquals(second, FakeSpeech().generateWav("한 줄"))
    }

    @Test
    fun `읽는 문구 한도를 유니코드 코드 포인트로 검사한다`() {
        val longest = "😀".repeat(1000)
        val wav = speech.generateWav(longest)
        AudioSystem.getAudioInputStream(wav.inputStream()).use { audio ->
            assertEquals(100_200L * 48, audio.frameLength)
        }
        assertThrows(IllegalArgumentException::class.java) { speech.generateWav(longest + "가") }
        assertThrows(IllegalArgumentException::class.java) { speech.generateWav("") }
    }
}
