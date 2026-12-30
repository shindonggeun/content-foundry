package foundry.domainlayer.speech.application.service

import foundry.domainlayer.speech.application.port.out.SpeechPort
import foundry.domainlayer.speech.domain.model.CaptionCue
import foundry.domainlayer.speech.domain.model.CaptionTarget
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.SpeechSegment

/** 한 편의 대본을 편집하는 동안만 사용한다. 다른 채널이나 음색과 공유하지 않는다. */
class SpeechTiming(private val speech: SpeechPort) {
    private var previous: Map<String, Int> = emptyMap()

    /** 직전 성공한 미리보기와 읽는 문구가 같으면 길이만 재사용하고, 시각은 처음부터 다시 계산한다. */
    fun preview(
        segments: List<SpeechSegment>,
        target: CaptionTarget,
        gapMs: Int = 0,
        dictionary: PronunciationDictionary = PronunciationDictionary(),
    ): List<CaptionCue> {
        require(gapMs in 0..2000) { "구간 사이 쉼은 0~2000ms여야 합니다" }
        require(segments.isNotEmpty() && segments.indices.all { segments[it].seq == it + 1 }) {
            "음성 구간은 1부터 순서대로 필요합니다"
        }
        val durations = mutableMapOf<String, Int>()
        var startMs = 0
        val readings = segments.map(dictionary::applyTo)
        val cues = readings.map { segment ->
            val duration = durations.getOrPut(segment.spokenText) {
                previous[segment.spokenText] ?: speech.durationMs(segment.spokenText)
            }
            // 합산 전에 남은 길이와 대조한다. 넘치는 구간을 자르거나 재생 속도를 바꾸지 않는다.
            require(duration in 1..(target.durationMs - startMs)) { "구간 ${segment.seq}의 음성 길이가 잘못됐습니다" }
            val endMs = startMs + duration
            val cue = CaptionCue(segment.seq, startMs, endMs, segment.displayText)
            startMs = endMs + gapMs
            cue
        }
        target.validate(segments, cues)
        previous = durations
        return cues
    }
}
