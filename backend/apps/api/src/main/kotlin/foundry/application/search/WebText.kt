package foundry.application.search

import java.text.Normalizer

private val UNSTORABLE = Regex("""(?U)[\p{Cc}\p{Cs}&&\S]""")
private val SPACES = Regex("""(?U)\s+""")

/**
 * 밖에서 온 글을 저장할 수 있는 한 줄로 만든다. 공백은 하나로 합치고, 제어 문자와 짝 없는 surrogate 는 지운다.
 * [maxChars] 를 넘으면 뒤를 버린다. 비면 빈 문자열이다.
 */
internal fun oneLine(text: String, maxChars: Int = Int.MAX_VALUE): String =
    Normalizer.normalize(text.replace(UNSTORABLE, "").replace(SPACES, " ").trim(), Normalizer.Form.NFC).cutTo(maxChars)

/** 유니코드 글자로 센다. DB 와 JSON 의 길이와 같다. */
internal fun String.cutTo(maxChars: Int): String =
    if (codePointCount(0, length) <= maxChars) this else substring(0, offsetByCodePoints(0, maxChars)).trimEnd()
