package foundry.domainlayer.speech.domain.model

import foundry.domainlayer.provider.domain.model.isReadable
import foundry.domainlayer.provider.domain.model.speechCharacters
import foundry.global.hash.stableHash
import java.util.UUID

/** DB 의 `narration_tracks_line_count`(V32) 와 같다. */
private const val MAX_LINES = 200

/** 줄 음성은 60초까지다(V32). 가짜 음성의 200ms 와 글자마다 100ms 로 60초인 글자 수이고, 이보다 길면 만들어도 저장하지 못한다. */
private const val MAX_SPOKEN_CHARACTERS = 598

/** 글자 하나는 UTF-16 으로 둘까지라, 문구가 이보다 길면 반드시 [MAX_SPOKEN_CHARACTERS] 를 넘는다. */
private const val MAX_SPOKEN_LENGTH = MAX_SPOKEN_CHARACTERS * 2

/** 장면 하나의 승인한 문구. */
class NarrationScene(val id: UUID, val seq: Int, val caption: String, val narration: String)

/** [lineNo] 는 트랙 전체의 순서다. [narrationText] 는 승인한 읽기 원문이고 [spokenText] 는 사전을 적용한 것이다. */
@ConsistentCopyVisibility
data class NarrationLine private constructor(
    val lineNo: Int,
    val sceneId: UUID,
    val displayText: String,
    val narrationText: String,
    val spokenText: String,
    val lineKey: String,
) {
    companion object {
        /** 새 줄. 키는 따로 받지 않고 음색과 읽는 문구에서 계산한다. */
        fun of(lineNo: Int, sceneId: UUID, displayText: String, narrationText: String, spokenText: String, voice: SpeechVoice) =
            NarrationLine(lineNo, sceneId, displayText, narrationText, spokenText, voice.lineKey(spokenText))

        /**
         * 저장한 행. 음색 표가 그 뒤에 바뀌었을 수 있어 키를 저장한 그대로 둔다.
         * 공급사에 보내기 전에 [SpeechVoice.lineKey] 로 다시 계산해 [lineKey] 와 비교한다.
         */
        fun stored(lineNo: Int, sceneId: UUID, displayText: String, narrationText: String, spokenText: String, lineKey: String) =
            NarrationLine(lineNo, sceneId, displayText, narrationText, spokenText, lineKey)
    }
}

/**
 * 대본 승인 하나로 고정한 줄 계획. 승인이 지금도 유효한지는 담지 않는다. 음성을 만들거나 시간을 맞추는 쪽이
 * 그때 다시 확인한다. [dictionaryVersion] 이 null 이면 사전 없이 읽는다.
 */
data class NarrationTrack(
    val id: UUID,
    val revisionId: UUID,
    val scriptApprovalId: UUID,
    val voiceId: String,
    val dictionaryVersion: Int?,
    val lines: List<NarrationLine>,
) {
    /** 사전 버전은 넣지 않는다. 새 버전이 이 대본의 어느 줄도 바꾸지 않으면 앞의 계획을 그대로 쓴다. */
    val inputHash: String
        get() = stableHash(
            "narration-track-v1", "$scriptApprovalId", voiceId,
            *lines.flatMap { listOf("${it.sceneId}", "${it.lineNo}", it.displayText, it.lineKey) }.toTypedArray(),
        )
}

/** [sceneSeq] 가 null 이면 대본 전체, [lineNo] 가 null 이면 장면 전체의 문제다. [lineNo] 는 장면 안에서 1부터 센다. */
data class NarrationProblem(val sceneSeq: Int?, val lineNo: Int?, val reason: String)

/** 지금의 승인과 사전으로는 계획할 수 없다. 음성 방식과 음색은 설정을 고쳐 다시 승인하고, 사전으로 풀 수 없는 문제는 대본을 고친다. */
class NarrationPlanRejectedException(val problems: List<NarrationProblem>) :
    RuntimeException("줄로 나눌 수 없는 대본입니다. 문제 ${problems.size}개")

/**
 * 장면의 자막과 읽기를 줄끼리 짝짓는다. 승인한 문구를 자르거나 줄바꿈을 더하지 않는다.
 * @throws NarrationPlanRejectedException 처음 만난 것만이 아니라 찾은 문제 모두
 */
fun planNarration(scenes: List<NarrationScene>, dictionary: PronunciationDictionary, voice: SpeechVoice): List<NarrationLine> {
    val problems = mutableListOf<NarrationProblem>()
    val lines = mutableListOf<NarrationLine>()
    var lineCount = 0
    for (scene in scenes) {
        fun report(lineNo: Int?, reason: String?) {
            if (reason != null) problems += NarrationProblem(scene.seq, lineNo, reason)
        }
        val captions = scene.caption.split('\n')
        val narrations = scene.narration.split('\n')
        captions.forEachIndexed { index, text -> report(index + 1, if (text.isBlank()) "자막에 빈 줄이 있습니다" else displayProblem(text)) }
        narrations.forEachIndexed { index, text -> if (text.isBlank()) report(index + 1, "읽기에 빈 줄이 있습니다") }

        val paired = captions.size == narrations.size
        val pairs = when {
            paired -> captions.zip(narrations)
            displayProblem(scene.caption) == null -> listOf(scene.caption to scene.narration)
            // 고친 뒤 줄마다 읽을지 한 번에 읽을지 몰라 읽기의 길이와 글자는 아직 판정하지 않는다
            else -> emptyList<Pair<String, String>>().also {
                report(null, "자막 ${captions.size}줄과 읽기 ${narrations.size}줄을 짝지을 수 없습니다")
            }
        }
        pairs.forEachIndexed { index, (display, narration) ->
            lineCount++
            val spoken = dictionary.applyTo(narration, enough = MAX_SPOKEN_LENGTH)
            if (narration.isNotBlank()) {
                report(if (paired) index + 1 else null, readingProblem(narration) ?: spokenProblem(spoken))
            }
            // 거절할 대본의 줄은 쓰지 않으므로 쌓지 않는다
            if (problems.isEmpty() && lineCount <= MAX_LINES) {
                lines += NarrationLine.of(lineCount, scene.id, display, narration, spoken, voice)
            }
        }
    }
    if (lineCount > MAX_LINES) problems += NarrationProblem(null, null, "대본 전체는 ${MAX_LINES}줄까지입니다. 지금 ${lineCount}줄입니다")
    if (problems.isNotEmpty()) throw NarrationPlanRejectedException(problems)
    return lines
}

/** 사전을 적용한 문구를 음성으로 만들 수 없는 이유. 만들 수 있으면 null. */
private fun spokenProblem(spoken: String): String? = when {
    speechCharacters(spoken) > MAX_SPOKEN_CHARACTERS -> "발음 사전을 적용한 문구가 ${MAX_SPOKEN_CHARACTERS}자를 넘어 음성이 60초를 넘습니다"
    !isReadable(spoken) -> "읽을 글자나 숫자가 없습니다"
    else -> readingProblem(spoken)?.let { "발음 사전을 적용한 $it" }
}
