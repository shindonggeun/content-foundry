package foundry.domainlayer.production.domain.model

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/**
 * MP4 의 `moov/mvhd` 에 적힌 길이. 영상을 디코딩하지 않는다. 찾지 못하면 null.
 *
 * 공급사가 답한 길이는 파일과 다를 수 있고, 저장만 하고 멈춘 영상을 다음 실행이 쓸 때는 남아 있지도 않다.
 */
fun mp4DurationMs(bytes: ByteArray): Int? = try {
    ByteBuffer.wrap(bytes).box("moov")?.box("mvhd")?.let { header ->
        // version 1 바이트와 flags 3 바이트, 만든 시각과 고친 시각이 앞에 있다
        val long = (header.getInt() ushr 24) == 1
        header.position(header.position() + if (long) 16 else 8)
        val timescale = header.getInt().toLong() and UINT
        val duration = if (long) header.getLong() else header.getInt().toLong() and UINT
        // 길이를 모르면 모든 비트가 1 이다
        val known = timescale > 0 && duration > 0 && (long || duration != UINT)
        if (known) Math.toIntExact(Math.multiplyExact(duration, 1000L) / timescale) else null
    }
} catch (_: BufferUnderflowException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: ArithmeticException) {
    null
}

private const val UINT = 0xffff_ffffL

/** 바로 아래에서 [type] 상자를 찾아 그 내용만 돌려준다. */
private fun ByteBuffer.box(type: String): ByteBuffer? {
    while (remaining() >= 8) {
        val start = position()
        val size = getInt().toLong() and UINT
        val name = ByteArray(4).also(::get).toString(Charsets.ISO_8859_1)
        val end = when (size) {
            0L -> limit().toLong()
            1L -> start + getLong()
            else -> start + size
        }
        require(end >= position() && end <= limit()) { "상자가 파일을 벗어납니다" }
        if (name == type) return slice(position(), end.toInt() - position())
        position(end.toInt())
    }
    return null
}
