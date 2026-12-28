package foundry.application.conversation

import foundry.application.MULTI_LINE_TEXT_WITH_TABS

/** `conversation_messages_answer` 의 길이와 같다. */
private const val MAX_IMPORTED_CHARS = 100_000

/** 옮기면서 생긴 흔적만 고친다. 파일 맨 앞의 BOM 하나와 Windows 의 줄바꿈이다. 저장한 글은 바꿀 수 없어 다른 글자는 그대로 둔다. */
internal fun normalizeImported(raw: String): String =
    raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

/** [normalizeImported] 를 거친 글을 저장할 수 없는 이유. 저장할 수 있으면 null. 이유에는 위치와 코드만 적고 글은 넣지 않는다. */
internal fun importedProblem(text: String): String? {
    val length = text.codePointCount(0, text.length)
    if (length > MAX_IMPORTED_CHARS) return "줄바꿈을 맞춘 뒤 ${MAX_IMPORTED_CHARS}자까지입니다. 지금 ${length}자입니다"
    if (MULTI_LINE_TEXT_WITH_TABS.matches(text)) return null
    var line = 1
    for (code in text.codePoints()) {
        if (code == '\n'.code) line++ else if (isRefused(code)) return "${line}번째 줄에 저장할 수 없는 글자 U+%04X 가 있습니다".format(code)
    }
    return "글이 없습니다"
}

/** `codePoints` 는 짝 없는 surrogate 를 그대로 준다. */
private fun isRefused(code: Int): Boolean =
    code != '\t'.code && Character.getType(code).toByte() in setOf(Character.CONTROL, Character.SURROGATE)
