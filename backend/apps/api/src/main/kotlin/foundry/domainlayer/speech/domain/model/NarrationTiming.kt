package foundry.domainlayer.speech.domain.model

import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import java.util.UUID

private const val FPS = 30

/**
 * 음성마다 뒤에 두는 한 프레임. 렌더는 음성을 프레임에 맞춰 최대 한 프레임 늦게 시작하므로, 이만큼 비우지 않으면
 * 다음 음성과 겹치거나 영상 끝에서 잘린다.
 */
private const val MARGIN_MS = (1000 + FPS - 1) / FPS

/** `workers/render/src/timeline.ts` 의 MAX_VOICE_GAP_MS 와 같다. */
private const val MAX_SILENCE_MS = 2_000

/** 저장된 줄 음성과 그 파일. [rightsStatus] 는 읽은 때의 값이고 나머지는 바뀌지 않는다. */
data class NarrationAudio(
    val lineKey: String,
    val voiceId: String,
    val spokenText: String,
    val sourceMode: SourceMode,
    val commercialUse: Boolean,
    val assetId: UUID,
    val durationMs: Int,
    val sha256: String,
    val rightsStatus: RightsStatus,
) {
    /** 타임라인에 적을 권리. 상업 이용이 안 되는 음성은 파일의 권리를 확인했어도 공개할 수 없다. */
    val timelineRights: RightsStatus get() = if (commercialUse) rightsStatus else RightsStatus.NOT_PUBLISHABLE
}

/** 음성은 [cue] 의 시작에 재생한다. */
data class TimedCaption(val cue: CaptionCue, val voice: NarrationAudio)

/** [approvedMs] 는 승인한 대본의 장면 길이다. */
data class TimedScene(val sceneId: UUID, val startMs: Int, val endMs: Int, val approvedMs: Int) {
    /** 음성에 맞추느라 승인한 길이보다 늘어난 시간. 줄었으면 음수다. */
    val extraMs: Int get() = endMs - startMs - approvedMs
}

/** 렌더 타임라인에 옮길 시각. 저장하지 않고 필요할 때 다시 계산한다. */
data class NarrationTiming(val captions: List<TimedCaption>, val scenes: List<TimedScene>) {
    val fps: Int get() = FPS
    val durationMs: Int get() = captions.last().cue.endMs

    /** 같은 문구를 두 번 읽으면 자막 둘이 한 파일을 쓴다. 타임라인의 `assets` 에는 한 번만 넣는다. */
    val voices: List<NarrationAudio> get() = captions.map { it.voice }.distinct()

    /** 렌더의 `validateTimeline` 이 거절할 시각. 장면 그림과 음악, 효과음은 여기서 알 수 없다. */
    fun problems(segments: List<SpeechSegment>): List<CaptionProblem> = buildList {
        if (durationMs > MAX_VIDEO_MS) add(CaptionProblem(null, "영상이 ${durationMs}ms로 ${MAX_VIDEO_MS}ms를 넘습니다"))
        addAll(CaptionTarget(durationMs.coerceAtMost(MAX_VIDEO_MS), FPS).problems(segments, captions.map { it.cue }))
        // 음성은 올림한 프레임에 시작한다. MARGIN_MS 를 줄이면 여기서 걸린다
        fun startFrame(ms: Int) = (ms * FPS + 999) / 1_000
        captions.forEach { (cue, voice) ->
            val shownMs = cue.endMs - cue.startMs
            if (voice.durationMs > shownMs) add(CaptionProblem(cue.seq, "음성이 ${voice.durationMs}ms로 자막 ${shownMs}ms보다 깁니다"))
            if (startFrame(cue.startMs) * 1_000 + voice.durationMs * FPS > startFrame(durationMs) * 1_000) {
                add(CaptionProblem(cue.seq, "${cue.startMs}ms에 시작한 ${voice.durationMs}ms 음성이 영상 끝 ${durationMs}ms에서 잘립니다"))
            }
        }
        // 지금 계산은 한 프레임만 쉬어 걸리지 않는다. 쉼을 늘리면 렌더보다 먼저 거절한다
        val quietFrom = listOf(0) + captions.map { it.cue.startMs + it.voice.durationMs }
        val quietUntil = captions.map { it.cue.startMs } + durationMs
        quietFrom.zip(quietUntil).forEachIndexed { index, (from, until) ->
            if (until - from > MAX_SILENCE_MS) {
                val reason = "${from}ms부터 ${until}ms까지 음성 없는 시간이 ${MAX_SILENCE_MS}ms를 넘습니다"
                add(CaptionProblem((index + 1).coerceAtMost(captions.size), reason))
            }
        }
        // 줄이 장면 순서와 다르게 저장됐으면 장면이 이어지지 않는다. DB 는 이 순서를 보지 않는다
        var previousEnd = 0
        scenes.forEachIndexed { index, scene ->
            if (scene.startMs != previousEnd) {
                val captionNo = captions.find { it.cue.startMs == scene.startMs }?.cue?.seq
                val reason = "장면 ${index + 1}이 ${scene.startMs}ms에 시작해 앞 장면이 끝나는 ${previousEnd}ms와 이어지지 않습니다"
                add(CaptionProblem(captionNo, reason))
            }
            previousEnd = scene.endMs
        }
    }
}

/** 렌더에 넘길 시각을 만들 수 없다. [problems] 의 번호는 [track] 의 줄 번호다. */
class NarrationTimingRejectedException(val track: NarrationTrack, val problems: List<CaptionProblem>) :
    RuntimeException("음성에 자막 시간을 맞출 수 없습니다. 문제 ${problems.size}개")

/**
 * 음성을 차례로 이어 자막과 장면의 시각을 정한다. 음성을 자르거나 빠르게 하지 않고, 장면은 승인한 길이가 아니라 음성을 따른다.
 *
 * @param approvedScenes 승인한 장면의 길이를 장면 순서대로
 * @param audios `lineKey` 마다 저장된 줄 음성
 * @throws NarrationTimingRejectedException 음성이 없는 줄이 있거나 렌더가 거절할 시각이다. 찾은 문제 모두
 */
fun timeNarration(track: NarrationTrack, approvedScenes: Map<UUID, Int>, audios: Map<String, NarrationAudio>): NarrationTiming {
    val missing = track.lines.filter { track.voiceOf(it, audios) == null }.map {
        CaptionProblem(it.lineNo, if (it.lineKey in audios) "저장된 음성의 음색이나 읽은 문구가 계획과 다릅니다" else "음성이 없습니다")
    }
    if (missing.isNotEmpty()) throw NarrationTimingRejectedException(track, missing)

    var startMs = 0
    val captions = track.lines.map { line ->
        val voice = checkNotNull(track.voiceOf(line, audios))
        val endMs = startMs + voice.durationMs + MARGIN_MS
        TimedCaption(CaptionCue(line.lineNo, startMs, endMs, line.displayText), voice).also { startMs = endMs }
    }
    val byScene = captions.groupBy({ track.lines[it.cue.seq - 1].sceneId }, { it.cue })
    val scenes = approvedScenes.map { (id, approvedMs) ->
        byScene.getValue(id).let { TimedScene(id, it.first().startMs, it.last().endMs, approvedMs) }
    }
    val timing = NarrationTiming(captions, scenes)
    val problems = timing.problems(track.lines.map { SpeechSegment(it.lineNo, it.displayText, it.spokenText) })
    if (problems.isNotEmpty()) throw NarrationTimingRejectedException(track, problems)
    return timing
}

/** 앞의 것이 우선이다. 줄마다 하나만 답하며, 앞의 셋은 권리를 확인해도 풀리지 않고 음성을 새로 만들어야 한다. */
enum class CommercialBlockReason {
    /** 줄 음성이 없거나 계획과 다르다. */
    NO_VOICE,
    MOCK_VOICE,

    /** 상업 이용이 안 되는 요금제로 만들었다. 요금제를 올려도 이미 만든 음성은 그대로다. */
    NOT_COMMERCIAL_PLAN,
    RIGHTS_NOT_CLEARED,
}

data class CommercialBlock(val lineNo: Int, val reason: CommercialBlockReason)

/** 상업 이용을 막는 줄 모두. 비어 있어야 최종 영상에 쓸 수 있다. */
fun commercialBlocks(track: NarrationTrack, audios: Map<String, NarrationAudio>): List<CommercialBlock> =
    track.lines.mapNotNull { line ->
        val voice = track.voiceOf(line, audios)
        val reason = when {
            voice == null -> CommercialBlockReason.NO_VOICE
            voice.sourceMode == SourceMode.MOCK -> CommercialBlockReason.MOCK_VOICE
            // 파일의 권리는 요금제와 따로 바뀔 수 있어 권리만 보지 않는다
            !voice.commercialUse -> CommercialBlockReason.NOT_COMMERCIAL_PLAN
            voice.rightsStatus != RightsStatus.CLEARED -> CommercialBlockReason.RIGHTS_NOT_CLEARED
            else -> null
        }
        reason?.let { CommercialBlock(line.lineNo, it) }
    }

/** DB 는 키가 내용과 맞는지 보지 않으므로 음색과 문구도 같아야 그 줄의 음성이다. */
internal fun NarrationTrack.voiceOf(line: NarrationLine, audios: Map<String, NarrationAudio>): NarrationAudio? =
    line.voiceIn(audios, voiceId)

internal fun NarrationLine.voiceIn(audios: Map<String, NarrationAudio>, voiceId: String): NarrationAudio? =
    audios[lineKey]?.takeIf { it.voiceId == voiceId && it.spokenText == spokenText }
