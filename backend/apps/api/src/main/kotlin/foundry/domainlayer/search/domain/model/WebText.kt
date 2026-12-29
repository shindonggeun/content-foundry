package foundry.domainlayer.search.domain.model

import java.text.Normalizer

/**
 * 저장할 수 없거나, 사람에게는 보이지 않고 모델만 읽는 글자. 뒤의 것은 폭이 없는 글자, 글의 방향을 바꾸는 글자,
 * 태그 글자와 이체자 선택자다. 글자를 잇거나 가르는 U+200C, U+200D 와 이모지 모양의 U+FE0F 는 글의 일부라 남긴다.
 */
private val REMOVED = Regex(
    """(?U)[\p{Cc}\p{Cs}&&\S]|""" +
        """[\x{AD}\x{200B}\x{202A}-\x{202E}\x{2060}-\x{2064}\x{2066}-\x{2069}\x{FEFF}\x{FFF9}-\x{FFFB}""" +
        """\x{E0000}-\x{E007F}\x{E0100}-\x{E01EF}]""",
)
private val SPACES = Regex("""(?U)\s+""")

/** NFC 는 이어진 결합 문자를 정렬하는 데 제곱 시간을 쓰고 중간에 멈추지도 않는다. 실제 글은 몇 개를 넘지 않는다. */
private val LONG_MARKS = Regex("""(\p{M}{30})\p{M}+""")

/**
 * 밖에서 온 글을 저장할 수 있는 한 줄로 만든다. 공백은 하나로 합치고, 보이지 않는 글자와 짝 없는 surrogate 는 지운다.
 * [maxChars] 를 넘으면 뒤를 버린다. 비면 빈 문자열이다.
 */
internal fun oneLine(text: String, maxChars: Int = Int.MAX_VALUE): String {
    val line = text.replace(REMOVED, "").replace(SPACES, " ").trim().replace(LONG_MARKS, "$1")
    return Normalizer.normalize(line, Normalizer.Form.NFC).cutTo(maxChars)
}

/** 유니코드 글자로 센다. DB 와 JSON 의 길이와 같다. */
internal fun String.cutTo(maxChars: Int): String =
    if (codePointCount(0, length) <= maxChars) this else substring(0, offsetByCodePoints(0, maxChars)).trimEnd()
