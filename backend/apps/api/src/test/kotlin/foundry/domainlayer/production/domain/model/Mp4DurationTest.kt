package foundry.domainlayer.production.domain.model

import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.domain.model.Artifact
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.VideoInput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.time.Instant

class Mp4DurationTest {
    private val ftyp = box("ftyp", "isom".toByteArray())

    /** 렌더는 `assets` 에 적은 길이가 파일과 2ms 넘게 다르면 거절한다. 앞 실행이 저장한 파일도 공급사가 알려 준 값과 같아야 한다. */
    @Test
    fun `a stored clip is as long as the provider said`() {
        val provider = FakeProvider()
        val input = VideoInput("문구", Artifact("image/png", byteArrayOf(1)), SCENE_WIDTH, SCENE_HEIGHT, 5000)
        val submission = provider.submit(provider.prepare(ProviderRequest("request-1", input, Instant.EPOCH)))
        val clip = provider.collect(submission.ref).artifacts.single()
        assertEquals(15_000 to 15_000, clip.durationMs to mp4DurationMs(clip.bytes))
    }

    @Test
    fun `both versions of the header are read`() {
        assertEquals(4_004, mp4DurationMs(ftyp + box("moov", box("trak", ByteArray(8)) + header(24_000, 96_096))))
        assertEquals(4_004, mp4DurationMs(ftyp + box("moov", header(24_000, 96_096, long = true))))
    }

    @Test
    fun `a file without a known length has none`() {
        val movie = ftyp + box("moov", header(1000, 5000))
        val broken = listOf(
            ByteArray(0), "OggS".toByteArray(), ftyp, ftyp + box("moov", ByteArray(0)), ftyp + header(1000, 5000),
            ftyp + box("moov", header(0, 5000)), ftyp + box("moov", header(1000, 0)), ftyp + box("moov", header(1000, 0xffff_ffff)),
            ftyp + box("moov", header(1, Long.MAX_VALUE, long = true)), ftyp + box("moov", header(1000, -1, long = true)),
        ) + (ftyp.size until movie.size).map { movie.copyOf(it) }
        broken.forEachIndexed { index, bytes -> assertNull(mp4DurationMs(bytes), "$index") }
    }

    private fun header(timescale: Int, duration: Long, long: Boolean = false): ByteArray {
        val body = ByteBuffer.allocate(if (long) 32 else 20).putInt(if (long) 1 shl 24 else 0)
        if (long) body.putLong(0).putLong(0).putInt(timescale).putLong(duration)
        else body.putInt(0).putInt(0).putInt(timescale).putInt(duration.toInt())
        return box("mvhd", body.array())
    }

    private fun box(type: String, body: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
}
