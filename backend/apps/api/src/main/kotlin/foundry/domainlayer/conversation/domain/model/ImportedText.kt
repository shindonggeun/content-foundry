package foundry.domainlayer.conversation.domain.model

import foundry.global.validation.MULTI_LINE_TEXT_WITH_TABS

/** `conversation_messages_answer` 의 길이와 같다. */
private const val MAX_IMPORTED_CHARS = 100_000

/** 옮기면서 생긴 흔적만 고친다. 파일 맨 앞의 BOM 하나와 Windows 의 줄바꿈이다. 저장한 글은 바꿀 수 없어 다른 글자는 그대로 둔다. */
internal fun normalizeImported(raw: String): String =
    raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

/** [normalizeImported] 를 거친 글을 저장할 수 없는 이유. 저장할 수 있으면 null. 이유에는 위치와 코드만 적고 글은 넣지 않는다. */
internal fun importedProblem(text: String): String? {
    val length = text.codePointCount(0, text.length)
    if (length > MAX_IMPORTED_CHARS) return "줄바꿈을 맞춘 뒤 ${MAX_IMPORTED_CHARS}자까지입니다. 지금 ${length}자입니다"
    var line = 1
    for (code in text.codePoints()) {
        if (code == '\n'.code) line++ else if (isRefused(code)) return "${line}번째 줄에 받지 않는 글자 U+%04X 가 있습니다".format(code)
    }
    return if (MULTI_LINE_TEXT_WITH_TABS.matches(text)) null else "글이 없습니다"
}

/**
 * 방향 제어 문자와 태그 문자는 화면에 보이지 않는다. 붙여 넣은 사람이 모르는 지시가 다음 메시지의 문맥으로 나가지 않게 막는다.
 * 폭 없는 글자는 이모지가 쓰므로 받는다. `codePoints` 는 짝 없는 surrogate 를 그대로 준다.
 */
private fun isRefused(code: Int): Boolean = when (code) {
    '\t'.code -> false
    in 0x202A..0x202E, in 0x2066..0x2069, in 0xE0000..0xE007F -> true
    else -> Character.getType(code).toByte().let { it == Character.CONTROL || it == Character.SURROGATE }
}
