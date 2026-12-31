package foundry.domainlayer.speech.domain.model

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** PCM 16비트 모노 WAV 의 규격. [durationMs] 는 프레임 수로 잰 길이를 올림한 값이다. */
data class WavAudio(val sampleRate: Int, val frames: Int) {
    val durationMs: Int get() = ((frames * 1000L + sampleRate - 1) / sampleRate).toInt()
}

private const val RIFF_HEADER = 12
private const val CHUNK_HEADER = 8
private const val FRAME_BYTES = 2

/** 16비트의 최대치 32,768 에서 3dB 낮은 값. 32768 / 10^(3/20) 을 버림했다. */
internal const val MAX_PEAK = 23_197

private class WavData(val sampleRate: Int, val offset: Int, val size: Int)

/**
 * 머리말이 말하는 크기를 믿지 않고 실제 바이트와 맞는지 본다. 버퍼를 새로 잡지 않는다.
 * @throws IllegalArgumentException PCM 16비트 모노가 아니거나 잘렸거나 크기가 거짓이다
 */
fun readWav(bytes: ByteArray): WavAudio = findData(bytes).let { WavAudio(it.sampleRate, it.size / FRAME_BYTES) }

/**
 * 가장 큰 샘플이 -3dBFS 를 넘으면 전체를 같은 비율로 낮춘다. 넘지 않으면 받은 그대로고, 작은 소리를 키우지 않는다.
 * 샘플 값만 본다. 샘플 사이에서 더 커지는 트루 피크(dBTP)는 재지 않는다.
 * @throws IllegalArgumentException [readWav] 와 같다
 */
fun limitPeak(bytes: ByteArray): ByteArray {
    val data = findData(bytes)
    val samples = data.offset until data.offset + data.size step FRAME_BYTES
    val source = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val peak = samples.maxOf { abs(source.getShort(it).toInt()) }
    if (peak <= MAX_PEAK) return bytes
    val limited = ByteBuffer.wrap(bytes.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
    // 정수로 나누면 0 쪽으로 버려져 상한을 넘지 않는다. 32,768 * 23,197 은 Int 안이다
    samples.forEach { limited.putShort(it, (source.getShort(it) * MAX_PEAK / peak).toShort()) }
    return limited.array()
}

private fun findData(bytes: ByteArray): WavData {
    val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(bytes.size >= RIFF_HEADER && bytes.tag(0) == "RIFF" && bytes.tag(8) == "WAVE") { "WAV 파일이 아닙니다" }
    require(wav.size(4) == bytes.size - 8L) { "WAV 크기가 실제와 다릅니다" }
    var sampleRate = 0
    var dataOffset = 0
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
                dataOffset = body
                dataSize = size.toInt()
            }
        }
        offset = body + (size + size % 2).toInt()
    }
    require(dataSize > 0) { "WAV 음성 데이터가 없습니다" }
    return WavData(sampleRate, dataOffset, dataSize)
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
