package foundry.domainlayer.speech.domain.model

import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.textProblem
import foundry.global.validation.withoutHiddenText
import java.time.Instant

private val entryText = ONE_LINE_TEXT.withoutHiddenText()

/** 표기나 읽기로 쓸 수 없는 이유. 쓸 수 있으면 null. */
internal fun pronunciationProblem(text: String): String? = textProblem(text, 1..1000, entryText)

/** 표기 하나와 그 읽기. 글자 규칙은 [PronunciationDictionary] 가 검사한다. */
data class PronunciationEntry(val written: String, val spoken: String)

/** 호출자가 선택한 한 채널의 발음 규칙을 복사한다. 긴 표기부터 원문에서 한 번만 찾는다. */
class PronunciationDictionary(entries: Map<String, String> = emptyMap()) {
    /** 받은 순서 그대로다. */
    val entries: List<PronunciationEntry> = entries.map { (written, spoken) -> PronunciationEntry(written, spoken) }

    private val rules = entries.toList().sortedByDescending { it.first.length }.groupBy { (term, _) ->
        require(pronunciationProblem(term) == null) { "발음 사전 표기가 잘못됐습니다" }
        term.first()
    }

    init {
        require(entries.values.all { pronunciationProblem(it) == null }) { "발음 사전 읽기가 잘못됐습니다" }
    }

    fun applyTo(segment: SpeechSegment): SpeechSegment = segment.copy(spokenText = applyTo(segment.spokenText))

    /**
     * 결과의 길이와 글자는 검사하지 않는다. 결과가 [enough] 를 넘으면 나머지를 바꾸지 않고 거기까지만 돌려준다.
     * 한 글자를 천 글자로 바꾸는 사전이 메모리를 채우지 않게 한다.
     */
    fun applyTo(source: String, enough: Int = Int.MAX_VALUE): String {
        if (rules.isEmpty()) return source
        return buildString {
            var index = 0
            while (index < source.length && length <= enough) {
                val match = rules[source[index]]?.firstOrNull { (term, _) ->
                    source.startsWith(term, index) &&
                        !(term.first().identifier() && source.getOrNull(index - 1).identifier()) &&
                        !(term.last().identifier() && source.getOrNull(index + term.length).identifier())
                }
                if (match == null) {
                    append(source[index++])
                } else {
                    append(match.second)
                    index += match.first.length
                }
            }
        }
    }

    // API는, Kafka를 같은 조사는 허용하고 OpenAPI, API_KEY의 일부는 바꾸지 않는다.
    private fun Char?.identifier() = this != null && (this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_')

    companion object {
        /** 저장할 목록이나 저장한 목록으로 만든다. 표기가 겹치면 어느 읽기가 맞는지 알 수 없어 거절한다. */
        fun of(entries: List<PronunciationEntry>): PronunciationDictionary {
            require(entries.distinctBy { it.written }.size == entries.size) { "발음 사전에 같은 표기가 두 번 있습니다" }
            return PronunciationDictionary(entries.associate { it.written to it.spoken })
        }
    }
}

/** 채널의 사전 한 버전. 1부터 하나씩 늘고 저장한 뒤에는 바뀌지 않는다. [entries] 는 저장된 그대로라 규칙에 어긋날 수 있다. */
class PronunciationDictionaryVersion(val version: Int, val entries: List<PronunciationEntry>, val updatedAt: Instant) {
    /**
     * 앱을 거치지 않고 넣은 행도 같은 규칙으로 다시 검사한다.
     * @throws IllegalArgumentException 저장된 항목이 규칙에 어긋난다
     */
    val dictionary: PronunciationDictionary get() = PronunciationDictionary.of(entries)
}
