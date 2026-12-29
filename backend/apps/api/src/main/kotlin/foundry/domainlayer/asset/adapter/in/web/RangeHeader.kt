package foundry.domainlayer.asset.adapter.`in`.web

import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.global.web.RangeNotSatisfiableException

private val SINGLE_RANGE = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)

/**
 * 보낼 구간. null 이면 전체다. 여러 구간과 틀린 형식은 무시한다(RFC 9110 14.2).
 *
 * [ifRange] 가 있으면 [etag] 와 같을 때만 구간을 보낸다. 날짜는 쓰지 않으므로 다른 값으로 본다.
 */
fun parseRange(header: String?, ifRange: String?, etag: String, size: Long): ByteRange? {
    if (header == null || ifRange != null && ifRange != etag) return null
    val (first, last) = SINGLE_RANGE.matchEntire(header.trim())?.destructured ?: return null
    if (first.isEmpty()) {
        if (last.isEmpty()) return null
        val suffix = last.toPosition()
        if (suffix == 0L) throw RangeNotSatisfiableException(size)
        return ByteRange(maxOf(0, size - suffix), size - 1)
    }
    val start = first.toPosition()
    val end = if (last.isEmpty()) Long.MAX_VALUE else last.toPosition()
    if (end < start) return null
    if (start >= size) throw RangeNotSatisfiableException(size)
    return ByteRange(start, minOf(end, size - 1))
}

/** Long 을 넘는 값은 어떤 파일보다도 크다. */
private fun String.toPosition(): Long = toLongOrNull() ?: Long.MAX_VALUE
