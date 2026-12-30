package foundry.domainlayer.speech.domain.model

import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import java.text.Normalizer

private val entryText = ONE_LINE_TEXT.withoutHiddenText()

/** 호출자가 선택한 한 채널의 발음 규칙을 복사한다. 긴 표기부터 원문에서 한 번만 찾는다. */
class PronunciationDictionary(entries: Map<String, String> = emptyMap()) {
    private val rules = entries.toList().sortedByDescending { it.first.length }.groupBy { (term, _) ->
        require(validEntry(term)) { "발음 사전 표기가 잘못됐습니다" }
        term.first()
    }

    init {
        require(entries.values.all(::validEntry)) { "발음 사전 읽기가 잘못됐습니다" }
    }

    fun applyTo(segment: SpeechSegment): SpeechSegment {
        if (rules.isEmpty()) return segment
        val source = segment.spokenText
        val reading = buildString {
            var index = 0
            while (index < source.length) {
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
        return segment.copy(spokenText = reading)
    }

    private fun validEntry(text: String) =
        text.codePointCount(0, text.length) in 1..1000 && entryText.matches(text) &&
            Normalizer.isNormalized(text, Normalizer.Form.NFC)

    // API는, Kafka를 같은 조사는 허용하고 OpenAPI, API_KEY의 일부는 바꾸지 않는다.
    private fun Char?.identifier() = this != null && (this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_')
}
