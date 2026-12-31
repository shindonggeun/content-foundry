package foundry.domainlayer.speech.domain.model

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** PCM 16비트 모노 WAV 의 규격. [durationMs] 는 프레임 수로 잰 길이를 올림한 값이다. */
data class WavAudio(val sampleRate: Int, val frames: Int) {
    val durationMs: Int get() = ((frames * 1000L + sampleRate - 1) / sampleRate).toInt()
}

private const val RIFF_HEADER = 12
private const val CHUNK_HEADER = 8
private const val FRAME_BYTES = 2

/**
 * 머리말이 말하는 크기를 믿지 않고 실제 바이트와 맞는지 본다. 버퍼를 새로 잡지 않는다.
 * @throws IllegalArgumentException PCM 16비트 모노가 아니거나 잘렸거나 크기가 거짓이다
 */
fun readWav(bytes: ByteArray): WavAudio {
    val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(bytes.size >= RIFF_HEADER && bytes.tag(0) == "RIFF" && bytes.tag(8) == "WAVE") { "WAV 파일이 아닙니다" }
    require(wav.size(4) == bytes.size - 8L) { "WAV 크기가 실제와 다릅니다" }
    var sampleRate = 0
    var dataSize = 0
    var offset = RIFF_HEADER
    while (offset < bytes.size) {
        require(bytes.size - offset >= CHUNK_HEADER) { "WAV 청크가 잘렸습니다" }
        val size = wav.size(offset + 4)
        val body = offset + CHUNK_HEADER
        // 홀수 크기의 청크에는 채움 바이트가 하나 붙는다
        require(size + size % 2 <= bytes.size - body) { "WAV 청크 크기가 실제와 다릅니다" }
        when (bytes.tag(offset)) {
            "fmt " -> {
                require(sampleRate == 0 && size >= 16) { "WAV 형식 정보가 잘못됐습니다" }
                sampleRate = wav.pcmSampleRate(body)
            }
            "data" -> {
                require(sampleRate > 0 && dataSize == 0) { "WAV 청크 순서가 잘못됐습니다" }
                require(size > 0 && size % FRAME_BYTES == 0L) { "WAV 음성 데이터가 비었거나 잘렸습니다" }
                dataSize = size.toInt()
            }
        }
        offset = body + (size + size % 2).toInt()
    }
    require(dataSize > 0) { "WAV 음성 데이터가 없습니다" }
    return WavAudio(sampleRate, dataSize / FRAME_BYTES)
}

private fun ByteBuffer.pcmSampleRate(at: Int): Int {
    val rate = getInt(at + 4)
    require(getShort(at).toInt() == 1 && getShort(at + 2).toInt() == 1 && getShort(at + 14).toInt() == 16) {
        "PCM 16비트 모노 WAV 만 받습니다"
    }
    require(rate in 8_000..192_000 && getInt(at + 8) == rate * FRAME_BYTES && getShort(at + 12).toInt() == FRAME_BYTES) {
        "WAV 샘플 속도가 잘못됐습니다"
    }
    return rate
}

/** 부호 없는 32비트. Int 로 읽으면 큰 값이 음수가 된다. */
private fun ByteBuffer.size(at: Int): Long = getInt(at).toLong() and 0xFFFF_FFFFL

private fun ByteArray.tag(at: Int) = String(this, at, 4, Charsets.ISO_8859_1)
