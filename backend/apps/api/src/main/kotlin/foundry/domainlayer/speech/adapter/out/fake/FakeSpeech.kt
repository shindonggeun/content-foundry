package foundry.domainlayer.speech.adapter.out.fake

import foundry.domainlayer.speech.application.port.out.SpeechPort
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 시간 계산 시험용. 한 구간에 200ms와 유니코드 코드 포인트마다 100ms를 배정한다. */
class FakeSpeech : SpeechPort {
    override fun durationMs(spokenText: String): Int =
        200 + 100 * spokenText.codePointCount(0, spokenText.length)

    /** 한 구간의 읽는 문구로 시험용 무음 WAV를 만든다. 길이 미리보기에서는 호출하지 않는다. */
    fun generateWav(spokenText: String): ByteArray {
        // SpeechSegment의 읽는 문구 한도 안에서만 PCM 버퍼를 할당한다.
        require(spokenText.codePointCount(0, spokenText.length) in 1..1000)
        val samples = durationMs(spokenText) * (SAMPLE_RATE / 1000)
        val dataSize = samples * BYTES_PER_SAMPLE
        // 16비트 모노 PCM의 무음은 0이다. 초기값을 그대로 두고 헤더만 쓴다.
        return ByteBuffer.allocate(HEADER_SIZE + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(capacity() - 8)
            put("WAVEfmt ".toByteArray())
            putInt(16) // PCM fmt 청크 길이
            putShort(1) // PCM
            putShort(1) // 모노
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * BYTES_PER_SAMPLE)
            putShort(BYTES_PER_SAMPLE.toShort())
            putShort((BYTES_PER_SAMPLE * 8).toShort())
            put("data".toByteArray())
            putInt(dataSize)
        }.array()
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val BYTES_PER_SAMPLE = 2
        const val HEADER_SIZE = 44
    }
}
