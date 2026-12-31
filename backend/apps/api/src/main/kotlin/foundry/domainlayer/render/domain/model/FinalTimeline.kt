package foundry.domainlayer.render.domain.model

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.render.domain.model.TimelineProblemCode.CAPTION_INVALID
import foundry.domainlayer.render.domain.model.TimelineProblemCode.INPUT_FILE_UNUSABLE
import foundry.domainlayer.render.domain.model.TimelineProblemCode.SCENE_COUNT_INVALID
import foundry.domainlayer.render.domain.model.TimelineProblemCode.SCENE_VIDEO_SHORT
import foundry.domainlayer.render.domain.model.TimelineProblemCode.SCENE_VISUAL_MISSING
import foundry.domainlayer.render.domain.model.TimelineProblemCode.SCENE_VOICE_UNCHECKED
import foundry.domainlayer.render.domain.model.TimelineProblemCode.TOO_MANY_FILES
import foundry.domainlayer.render.domain.model.TimelineProblemCode.VIDEO_TOO_LONG
import foundry.domainlayer.speech.domain.model.MAX_VIDEO_MS
import foundry.domainlayer.speech.domain.model.NarrationTiming
import foundry.domainlayer.speech.domain.model.displayProblem
import java.util.UUID

/** `contracts/timeline.schema.json` 의 장면 수 상한과 같다. */
private const val MAX_SCENES = 60

/** 같은 계약의 파일 수 상한. */
private const val MAX_FILES = 200

/** 앱이 만든 음성의 시각도 이 값에 맞춰져 있다. */
private const val FPS = 30

/** 한 프레임을 올림한 값. 이보다 짧으면 렌더가 자막을 거절한다. */
private const val MIN_CAPTION_MS = (1000 + FPS - 1) / FPS

/** 렌더가 받는 파일. 가져오기는 webp 도 받지만 렌더는 받지 않는다. */
private val EXTENSIONS = mapOf(AssetKind.IMAGE to setOf("png", "jpg"), AssetKind.VIDEO to setOf("mp4"))

/**
 * 승인한 장면과 화면에 쓸 파일. [visual] 이 null 이면 아직 없다.
 * @param voiceChecked 운영자가 [visual] 의 목소리를 듣고 [narration] 과 같다고 확인했다
 * @param maxGeneratedMs [visual] 이 null 인 까닭이 앞으로 만들 것이기 때문이면 만들 수 있는 가장 긴 영상. 접수의 판정에만 쓴다
 */
class FinalScene(
    val id: UUID,
    val approvedMs: Int,
    val caption: String,
    val narration: String,
    val visual: RenderInput?,
    val voiceChecked: Boolean = false,
    val maxGeneratedMs: Int? = null,
) {
    val pending: Boolean get() = visual == null && maxGeneratedMs != null
}

/** 타임라인에 적는 파일 하나. [rightsStatus] 는 파일의 권리보다 나쁠 수 있다. */
data class TimelineFile(
    val assetId: UUID, val kind: AssetKind, val extension: String, val sha256: String, val durationMs: Int?, val rightsStatus: RightsStatus,
) {
    constructor(input: RenderInput) :
        this(input.assetId, input.kind, input.extension, input.sha256, input.durationMs, input.rightsStatus)

    val fileName: String get() = renderFileName(assetId, extension)
}

data class PlacedScene(val startMs: Int, val endMs: Int, val assetId: UUID, val usesClipVoice: Boolean)

data class PlacedCaption(val startMs: Int, val endMs: Int, val text: String, val voiceAssetId: UUID? = null)

/** 완성본 한 편의 배치. 배경 음악과 효과음의 자리는 소리 계획에 따로 있고, 여기에는 그 파일만 더한다. */
data class FinalTimeline(
    val captionPresetId: String,
    val durationMs: Int,
    val files: List<TimelineFile>,
    val scenes: List<PlacedScene>,
    val captions: List<PlacedCaption>,
) {
    val fps: Int get() = FPS

    /** 소리 계획이 쓰는 파일을 더한다. 파일마다 한 번만 적는다. */
    fun withSounds(sounds: List<RenderInput>): FinalTimeline =
        copy(files = (files + sounds.map(::TimelineFile)).distinctBy { it.assetId })
}

/**
 * 배치를 만들 수 없는 이유. 작업의 시도에 적힌다. [RenderProblemCode] 와 이름이 같으면 고칠 것도 같다.
 * 뜻은 `docs/media-and-publication.md` 에 있다.
 */
enum class TimelineProblemCode {
    SCENE_VISUAL_MISSING, INPUT_FILE_UNUSABLE, SCENE_VIDEO_SHORT, SCENE_VOICE_UNCHECKED, CAPTION_INVALID, NARRATION_UNUSABLE,
    SCENE_COUNT_INVALID, VIDEO_TOO_LONG, TOO_MANY_FILES,
}

/**
 * @param sceneNo 1부터 센 장면 번호. null 이면 영상 전체의 문제다
 * @param reason 1차 확인을 하는 사람에게 보인다
 */
data class TimelineProblem(val sceneNo: Int?, val code: TimelineProblemCode, val reason: String)

/** 이 재료로는 완성본을 만들 수 없다. 재료를 바꾸기 전에는 다시 해도 같다. */
class TimelineRejectedException(val problems: List<TimelineProblem>) :
    RuntimeException("완성본을 합성할 수 없습니다. 문제 ${problems.size}개")

/**
 * 장면 영상에 든 목소리로 만드는 완성본. 장면은 승인한 길이를 따르고, 목소리가 그 안에 끝나는지는 렌더가 소리를 재서 본다.
 * @throws TimelineRejectedException 목소리를 확인하지 않은 장면이 하나라도 있거나 렌더가 거절할 배치다. 찾은 문제 모두
 */
fun timelineWithClipVoices(scenes: List<FinalScene>, captionPresetId: String): FinalTimeline {
    val problems = mutableListOf<TimelineProblem>()
    val captions = mutableListOf<PlacedCaption>()
    val ends = scenes.runningFold(0) { end, scene -> end + scene.approvedMs }
    val placed = scenes.mapIndexed { index, scene ->
        val voiced = scene.visual?.kind == AssetKind.VIDEO && scene.voiceChecked
        if (scene.visual != null && !voiced) {
            problems += TimelineProblem(index + 1, SCENE_VOICE_UNCHECKED, "목소리를 듣고 확인한 장면 영상이 아닙니다")
        }
        val shown = placeCaptions(captionLines(scene), ends[index], scene.approvedMs)
        shown.forEachIndexed { line, caption ->
            val reason = displayProblem(caption.text)
                ?: "보이는 시간이 한 프레임보다 짧습니다".takeIf { caption.endMs - caption.startMs < MIN_CAPTION_MS }
            if (reason != null) problems += TimelineProblem(index + 1, CAPTION_INVALID, "자막 ${line + 1}: $reason")
        }
        captions += shown
        Span(ends[index], ends[index + 1])
    }
    return build(scenes, placed, captions, emptyList(), captionPresetId, usesClipVoice = true, problems)
}

/**
 * 앱이 만든 줄 음성으로 만드는 완성본. 장면은 음성의 길이를 따르고 장면 영상의 소리는 쓰지 않는다.
 * [narration] 은 [scenes] 와 같은 승인으로 만든 것이어야 한다. 부르는 쪽이 확인한다.
 * @throws TimelineRejectedException 화면에 쓸 파일이 없거나 늘어난 장면보다 짧다. 찾은 문제 모두
 */
fun timelineWithNarration(scenes: List<FinalScene>, narration: NarrationTiming, captionPresetId: String): FinalTimeline {
    require(scenes.map { it.id } == narration.scenes.map { it.sceneId }) { "음성과 장면이 다른 대본의 것입니다" }
    val voices = narration.voices.map {
        TimelineFile(it.assetId, AssetKind.AUDIO, "wav", it.sha256, it.durationMs, it.timelineRights)
    }
    val captions = narration.captions.map { (cue, voice) -> PlacedCaption(cue.startMs, cue.endMs, cue.text, voice.assetId) }
    val placed = narration.scenes.map { Span(it.startMs, it.endMs) }
    return build(scenes, placed, captions, voices, captionPresetId, usesClipVoice = false, mutableListOf())
}

private class Span(val startMs: Int, val endMs: Int)

private fun build(
    scenes: List<FinalScene>, spans: List<Span>, captions: List<PlacedCaption>, voices: List<TimelineFile>,
    captionPresetId: String, usesClipVoice: Boolean, problems: MutableList<TimelineProblem>,
): FinalTimeline {
    val durationMs = spans.lastOrNull()?.endMs ?: 0
    if (scenes.size !in 1..MAX_SCENES) {
        problems += TimelineProblem(null, SCENE_COUNT_INVALID, "장면은 1~${MAX_SCENES}개여야 합니다. 지금 ${scenes.size}개입니다")
    }
    if (durationMs > MAX_VIDEO_MS) problems += TimelineProblem(null, VIDEO_TOO_LONG, "영상이 ${durationMs}ms로 ${MAX_VIDEO_MS}ms를 넘습니다")
    scenes.zip(spans).forEachIndexed { index, (scene, span) ->
        visualProblem(scene, span.endMs - span.startMs)?.let { (code, reason) -> problems += TimelineProblem(index + 1, code, reason) }
    }
    // 같은 파일을 두 장면이 쓰면 한 번만 적는다. 렌더는 겹친 ID 를 거절한다
    val visuals = scenes.mapNotNull { it.visual }
    val files = (visuals.map(::TimelineFile) + voices).distinctBy { it.assetId }
    val fileCount = files.size + scenes.count { it.pending }
    if (fileCount > MAX_FILES) problems += TimelineProblem(null, TOO_MANY_FILES, "파일은 ${MAX_FILES}개까지입니다. 지금 ${fileCount}개입니다")
    if (problems.isNotEmpty()) throw TimelineRejectedException(problems.sortedBy { it.sceneNo ?: 0 })

    return FinalTimeline(
        captionPresetId, durationMs, files,
        scenes.zip(spans).mapNotNull { (scene, span) ->
            scene.visual?.let { PlacedScene(span.startMs, span.endMs, it.assetId, usesClipVoice) }
        },
        captions,
    )
}

private fun visualProblem(scene: FinalScene, sceneMs: Int): Pair<TimelineProblemCode, String>? {
    val visual = scene.visual ?: return when {
        scene.maxGeneratedMs == null -> SCENE_VISUAL_MISSING to "장면에 쓸 그림이나 영상이 없습니다"
        sceneMs > scene.maxGeneratedMs ->
            SCENE_VISUAL_MISSING to "장면 ${sceneMs}ms가 앱이 만들 수 있는 영상 ${scene.maxGeneratedMs}ms보다 깁니다. 영상을 연결해야 합니다"
        else -> null
    }
    if (visual.extension !in EXTENSIONS[visual.kind].orEmpty()) {
        return INPUT_FILE_UNUSABLE to "렌더가 받지 않는 파일입니다: ${visual.kind} ${visual.extension}"
    }
    if (visual.kind != AssetKind.VIDEO) return null
    val videoMs = visual.durationMs ?: return INPUT_FILE_UNUSABLE to "영상의 길이를 알 수 없습니다"
    return if (videoMs < sceneMs) SCENE_VIDEO_SHORT to "영상이 ${videoMs}ms로 장면 ${sceneMs}ms보다 짧습니다" else null
}

/**
 * 자막과 그 자막이 차지할 몫. 한 화면에 들어가면 나누지 않는다. 나눌 때는 짝이 되는 읽기의 글자 수를 몫으로 쓰고,
 * 줄 수가 달라 짝을 모르면 자막의 글자 수를 쓴다.
 * 영상의 목소리가 어디서 끊기는지는 알 수 없어 글자 수로 어림한다.
 */
private fun captionLines(scene: FinalScene): List<Pair<String, Int>> {
    val lines = scene.caption.split('\n')
    if (lines.size <= 2) return listOf(scene.caption to 1)
    val narrations = scene.narration.split('\n').takeIf { it.size == lines.size } ?: lines
    return lines.zip(narrations) { line, narration -> line to narration.codePointCount(0, narration.length).coerceAtLeast(1) }
}

private fun placeCaptions(lines: List<Pair<String, Int>>, startMs: Int, sceneMs: Int): List<PlacedCaption> {
    val total = lines.sumOf { it.second }
    val ends = lines.runningFold(0) { sum, (_, share) -> sum + share }.map { startMs + (sceneMs.toLong() * it / total).toInt() }
    return lines.mapIndexed { index, (text, _) -> PlacedCaption(ends[index], ends[index + 1], text) }
}
