package foundry.domainlayer.conversation.domain.model

/** `conversation_messages_answer` 와 openapi 의 길이와 같다. */
private const val MAX_ANSWER_CHARS = 100_000

private val NOT_BLANK = Regex("""(?U)\S""")

/** 공급사가 보낸 조각을 저장할 수 있는 글로 잇는다. PostgreSQL 은 NUL 과 짝 없는 surrogate 를 저장하지 못한다. */
internal class AnswerText {
    private val received = StringBuilder()
    private var room = MAX_ANSWER_CHARS

    /** 조각의 끝에 걸린 앞쪽 surrogate. 다음 조각에서 짝을 찾는다. */
    private var pending: Char? = null

    /** 한도를 넘어 뒤를 버렸다. */
    var overflowed = false
        private set

    private var roundStart = 0

    /** 저장할 글. 공백만 받았으면 받지 않은 것으로 본다. DB 가 공백만 있는 답변의 완료를 거절한다. */
    val value: String get() = if (NOT_BLANK.containsMatchIn(received)) received.toString() else ""

    /** 이번 왕복에서 받은 글이 있다. "찾아볼게요" 처럼 도구를 쓰기 전에 적은 글만으로는 답변이 아니다. */
    val answered: Boolean get() = NOT_BLANK.find(received, roundStart) != null

    /** 이제부터 받는 글은 도구의 결과를 본 뒤의 글이다. */
    fun nextRound() {
        roundStart = received.length
    }

    /** 이번 조각에서 더해진 글. 클라이언트에는 이것만 보낸다. */
    fun append(delta: String): String {
        val added = StringBuilder(delta.length)
        for (char in delta) {
            val high = pending
            pending = null
            when {
                char.isHighSurrogate() -> pending = char
                char.isLowSurrogate() -> if (high != null) added.append(high).append(char)
                char != '\u0000' -> added.append(char)
            }
        }
        val count = added.codePointCount(0, added.length)
        if (count > room) {
            overflowed = true
            added.setLength(added.offsetByCodePoints(0, room))
        }
        room -= minOf(count, room)
        received.append(added)
        return added.toString()
    }
}
