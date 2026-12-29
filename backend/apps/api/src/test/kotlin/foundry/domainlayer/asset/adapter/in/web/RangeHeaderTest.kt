package foundry.domainlayer.asset.adapter.`in`.web

import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.global.web.RangeNotSatisfiableException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

private const val SIZE = 1000L
private const val ETAG = "\"abc\""

class RangeHeaderTest {
    @ParameterizedTest
    @CsvSource(
        "bytes=0-, 0, 999",
        "bytes=0-0, 0, 0",
        "bytes=100-199, 100, 199",
        "bytes=999-, 999, 999",
        "bytes=999-5000, 999, 999",
        "bytes=0-99999999999999999999, 0, 999",
        "bytes=-1, 999, 999",
        "bytes=-1000, 0, 999",
        "bytes=-99999999999999999999, 0, 999",
        "BYTES=1-2, 1, 2",
    )
    fun `one range is clipped to the file`(header: String, first: Long, last: Long) =
        assertEquals(ByteRange(first, last), parse(header))

    @ParameterizedTest
    @ValueSource(strings = ["bytes=1000-", "bytes=1000-1001", "bytes=-0", "bytes=99999999999999999999-"])
    fun `range outside the file is not satisfiable`(header: String) {
        assertEquals(SIZE, assertThrows(RangeNotSatisfiableException::class.java) { parse(header) }.size)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "bytes", "bytes=", "bytes=-", "bytes=a-b", "bytes=5-4", "bytes=0-1,3-4", "bytes=1-2-3", "items=0-1",
            "bytes=+1-2", "bytes=1 - 2", "bytes=١-٢",
        ],
    )
    fun `malformed and multiple ranges are ignored`(header: String) = assertNull(parse(header))

    @Test
    fun `if-range must equal the etag`() {
        assertEquals(ByteRange(1, 2), parse("bytes=1-2", ETAG))
        listOf("\"other\"", "abc", "W/$ETAG", "Fri, 25 Dec 2026 00:00:00 GMT").forEach {
            assertNull(parse("bytes=1-2", it))
            // 무시하는 구간은 범위를 벗어나도 416 이 아니다
            assertNull(parse("bytes=1000-", it))
        }
        assertNull(parse(null))
    }

    private fun parse(header: String?, ifRange: String? = null) = parseRange(header, ifRange, ETAG, SIZE)
}
