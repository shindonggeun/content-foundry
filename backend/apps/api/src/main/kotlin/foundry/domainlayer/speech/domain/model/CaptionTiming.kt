package foundry.domainlayer.speech.domain.model

import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import java.text.Normalizer

private val captionLine = ONE_LINE_TEXT.withoutHiddenText()
private val narration = MULTI_LINE_TEXT.withoutHiddenText()

/** 자막 한 항목으로 쓸 수 없는 이유. 쓸 수 있으면 null. */
internal fun displayProblem(text: String): String? {
    val lines = text.split('\n', limit = 3)
    return when {
        !Normalizer.isNormalized(text, Normalizer.Form.NFC) -> "자막의 정규화 형식이 잘못됐습니다"
        lines.size > 2 || !lines.all { it.codePointCount(0, it.length) <= 22 && captionLine.matches(it) } ->
            "자막은 한 줄에 1~22자, 최대 두 줄입니다"
        else -> null
    }
}

/** 한 번에 읽을 수 없는 이유. 읽을 수 있으면 null. */
internal fun readingProblem(text: String): String? = when {
    text.codePointCount(0, text.length) !in 1..1000 -> "읽는 문구는 1~1000자입니다"
    !narration.matches(text) || !Normalizer.isNormalized(text, Normalizer.Form.NFC) -> "읽는 문구가 잘못됐습니다"
    else -> null
}

/** 승인한 표시 문구는 줄바꿈과 공백을 포함해 원본 그대로 둔다. */
data class SpeechSegment(val seq: Int, val displayText: String, val spokenText: String = displayText) {
    init {
        require(seq > 0) { "구간 번호는 1부터 시작합니다" }
        (displayProblem(displayText) ?: readingProblem(spokenText))?.let { throw IllegalArgumentException("구간 $seq $it") }
    }
}

data class CaptionCue(val seq: Int, val startMs: Int, val endMs: Int, val text: String)

/** 타임라인과 같은 [startMs, endMs) 구간. 경계를 올림한 뒤에도 한 프레임 이상이어야 한다. */
data class CaptionTarget(val durationMs: Int, val fps: Int = 30) {
    init {
        require(durationMs in 1..60_000) { "영상 길이는 1~60000ms여야 합니다" }
        require(fps in 1..120) { "초당 프레임 수는 1~120이어야 합니다" }
    }

    private fun frame(ms: Int) = (ms * fps + 999) / 1000

    fun validate(segments: List<SpeechSegment>, cues: List<CaptionCue>) {
        require(segments.isNotEmpty() && segments.size == cues.size) { "대본과 자막의 구간 수가 맞지 않습니다" }
        var previousEnd = 0
        cues.forEachIndexed { index, cue ->
            val segment = segments[index]
            require(segment.seq == index + 1 && cue.seq == segment.seq) { "자막 순서가 잘못됐습니다" }
            require(cue.text == segment.displayText) { "구간 ${cue.seq}의 자막이 승인 문구와 다릅니다" }
            require(cue.startMs >= previousEnd && cue.startMs < cue.endMs && cue.endMs <= durationMs) {
                "구간 ${cue.seq}의 시간이 겹치거나 범위를 벗어났습니다"
            }
            require(frame(cue.startMs) < frame(cue.endMs)) { "구간 ${cue.seq}에 표시할 프레임이 없습니다" }
            previousEnd = cue.endMs
        }
    }
}
