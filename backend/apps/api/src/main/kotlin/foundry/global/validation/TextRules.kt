package foundry.global.validation

import java.text.Normalizer

/**
 * 사람이 쓴 문구의 글자 규칙. 공백만 있는 값, 제어 문자, 짝 없는 surrogate 를 받지 않는다.
 *
 * 공백은 유니코드 기준이다. ASCII 만 보면 전각 공백만 있는 값이 통과했다가 DB 의 `~ '\S'` 에서 거절돼 500 이 된다.
 * NUL 과 짝 없는 surrogate 도 PostgreSQL 이 저장하지 못한다.
 */
val ONE_LINE_TEXT = Regex("""(?sU)(?=.*\S)[^\p{Cc}\p{Cs}]+""")

/** [ONE_LINE_TEXT] 에 줄바꿈(`\n`)만 더 받는다. */
val MULTI_LINE_TEXT = Regex("""(?sU)(?=.*\S)[\n[^\p{Cc}\p{Cs}]]+""")

/** [MULTI_LINE_TEXT] 에 탭도 받는다. 대화에는 표나 코드를 붙여 넣는다. */
val MULTI_LINE_TEXT_WITH_TABS = Regex("""(?sU)(?=.*\S)[\n\t[^\p{Cc}\p{Cs}]]+""")

private const val HIDDEN_TEXT = """[\x{202A}-\x{202E}\x{2066}-\x{2069}\x{E0000}-\x{E007F}]"""

/**
 * 화면에 보이지 않거나 글의 방향을 뒤집는 글자도 받지 않는다. 여럿이 함께 쓰는 글에 둔다.
 * 숨긴 지시는 미리보기로 알 수 없어, 보내는 사람이 모르는 글이 그 사람의 이름으로 나간다.
 * 폭 없는 글자는 이모지가 쓰므로 막지 않는다.
 */
fun Regex.withoutHiddenText() = Regex("""(?![\s\S]*$HIDDEN_TEXT)""" + pattern)

/** [withoutHiddenText] 가 받지 않는 글자를 뺀다. 그 규칙 없이 저장한 글을 다른 문장에 끼워 넣을 때 쓴다. */
fun String.removeHiddenText(): String = replace(Regex(HIDDEN_TEXT), "")

/** 저장할 수 없는 글의 이유. 맞으면 null. [allowed] 는 위의 글자 규칙 가운데 하나다. */
internal fun textProblem(text: String, length: IntRange, allowed: Regex): String? = when {
    text.codePointCount(0, text.length) !in length -> "${length.first}~${length.last}자여야 합니다"
    !allowed.matches(text) -> "공백만 있거나 쓸 수 없는 문자가 있습니다"
    // 눈에 같은 글자가 다른 해시가 되지 않게 한다. 저장한 글자가 곧 해시한 글자라 조용히 고치지 않는다
    !Normalizer.isNormalized(text, Normalizer.Form.NFC) -> "NFC 로 정규화한 글자여야 합니다"
    else -> null
}
