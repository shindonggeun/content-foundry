package foundry.domainlayer.content.domain.model

import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import java.util.UUID

/** 도구가 아니라 이 앱에서 지원하는 클립 범위. 미연결 자동 도구의 사양은 미정이다. */
data class VideoToolInfo(
    val tool: VideoTool,
    val name: String,
    val manual: Boolean,
    val openUrl: String?,
    val minDurationMs: Int?,
    val maxDurationMs: Int?,
    val aspectRatios: List<String>,
    val enabled: Boolean = tool.enabled,
) {
    fun problem(durationMs: Int): String? = when {
        !enabled -> "사용할 수 없는 도구입니다"
        durationMs !in checkNotNull(minDurationMs)..checkNotNull(maxDurationMs) ->
            "$name 지원 길이는 ${minDurationMs}~${maxDurationMs}ms입니다. 장면 길이나 도구를 바꿔 주세요"
        else -> null
    }
}

val videoTools = listOf(
    VideoToolInfo(VideoTool.MUSE, "Muse", true, "https://www.meta.ai/", 4000, 30000, listOf("9:16")),
    VideoToolInfo(VideoTool.GOOGLE_FLOW, "Google Flow", true, "https://labs.google/fx/tools/flow", 4000, 8000, listOf("9:16")),
    VideoToolInfo(VideoTool.OFFICIAL_API, "공식 API", false, null, null, null, emptyList()),
    VideoToolInfo(VideoTool.SELF_HOSTED, "자체 모델 서버", false, null, null, null, emptyList()),
).associateBy { it.tool }

/** #46에서 계획을 승인할 때와 실행하기 전에 비교할 장면별 입력. 대본 해시에 포함하지 않는다. */
data class SceneTool(val sceneId: UUID, val tool: VideoTool, val version: Int, val settingsVersion: Int) {
    fun tag() = "\"$settingsVersion-$version\""

    /** 장면 영상의 목소리를 쓰는 방식([voice])이면 내레이션을 읽게 하고, 앱이 음성을 만들면 소리 없는 영상을 요청한다. */
    fun prompt(scene: SceneDraft, voice: VoiceSource): VideoPrompt {
        val info = videoTools.getValue(tool)
        val visual = scene.videoPrompt ?: scene.imagePrompt
        val spoken = voice == VoiceSource.SCENE_VIDEO
        val mute = if (spoken && tool == VideoTool.GOOGLE_FLOW) {
            "Google Flow 프롬프트는 목소리를 넣지 않습니다. 이 장면의 도구를 Muse로 바꿔 주세요"
        } else null
        val problem = mute ?: info.problem(scene.durationMs) ?: when {
            visual.isNullOrBlank() -> "장면에 영상 또는 이미지 설명을 적어 주세요"
            !safeVisual.matches(visual) || sensitive.containsMatchIn(visual) ->
                "주소나 인증 정보 없이 장면 설명만 적어 주세요"
            spoken && FENCE in visual -> "장면 설명에서 $FENCE 를 빼 주세요"
            spoken -> narrationProblem(scene)
            else -> null
        }
        val text = when {
            problem != null -> null
            spoken -> listOf(
                "${info.name} · Vertical 9:16, ${scene.durationMs} ms, with Korean voice-over. $MUSE_STYLE",
                visual,
                "Voice-over. One Korean narrator reads the text between the two $FENCE lines exactly once, word for word, " +
                    "at a natural pace, and finishes before the clip ends. " +
                    "No other speech, no background music, no sound effects.",
                FENCE,
                scene.narration,
                FENCE,
                "No on-screen text, captions, subtitles, letters, numbers, logos or overlays. Leave subtitle safe areas.",
            ).joinToString("\n")
            else -> {
                val style = if (tool == VideoTool.MUSE) MUSE_STYLE else "One continuous shot."
                "${info.name} · Vertical 9:16, ${scene.durationMs} ms, no audio. $style\n" +
                    "$visual\nNo text, captions, subtitles, letters, numbers, logos, narration or overlays. Leave subtitle safe areas."
            }
        }
        return VideoPrompt(this, scene.durationMs, text, problem, audio = spoken && tool == VideoTool.MUSE)
    }
}

private const val MUSE_STYLE = "720×1280, 24 fps."

/** 읽을 글의 처음과 끝. 화면이 복사를 허락하는 글자(`safePrompt`)로만 만든다. */
private const val FENCE = "---"

/** 한국어를 자연스럽게 읽을 수 있는 가장 빠른 속도로 본다. */
private const val MS_PER_CHARACTER = 100

/** 이 내레이션을 읽게 하지 못하는 이유. 없으면 null. 공개할 문장이라 낱말은 막지 않고 주소와 키의 모양만 막는다. */
private fun narrationProblem(scene: SceneDraft): String? {
    val count = scene.narration.codePoints().filter { !Character.isWhitespace(it) && !Character.isSpaceChar(it) }.count()
    val limit = scene.durationMs / MS_PER_CHARACTER
    return when {
        count > limit -> "내레이션이 공백을 빼고 ${count}자라 장면 길이 안에 다 읽지 못합니다. ${limit}자까지 줄이거나 장면을 늘려 주세요"
        FENCE in scene.narration || addressOrKey.containsMatchIn(scene.narration) ->
            "내레이션에 주소나 인증 정보처럼 보이는 글자나 $FENCE 가 있습니다. 읽는 대로 한글로 적어 주세요"
        else -> null
    }
}

// 자유 입력은 주소 구분자, 점으로 이은 호스트, 긴 불투명 식별자 등을 그대로 내보내지 않는다.
private val safeVisual = Regex("""[가-힣a-zA-Z0-9 ,.!?()'-]+""")
private val sensitive = Regex(
    """(?i)\.(?=\S)|[a-z0-9-]{24}|localhost|bearer|password|secret|token|api[ -]?key|sk-|토큰|비밀번호""",
)

// 내레이션용. 점 바로 뒤의 영문은 호스트로 본다. `3.5%` 와 문장 끝의 점은 통과하고 `Node.js` 는 막힌다.
private val addressOrKey = Regex(
    """(?i)://|@|[\p{L}\p{N}-]\.[a-z]|\d+\.\d+\.\d+\.\d+|[a-z0-9_-]{24}|(?<![a-z])sk-[a-z0-9]{8}|akia[a-z0-9]{16}|bearer\s+\S|localhost""",
)

/** [audio] 가 true 면 목소리까지 든 영상을 요청한다. */
data class VideoPrompt(
    val selection: SceneTool,
    val durationMs: Int,
    val text: String?,
    val problem: String?,
    val audio: Boolean,
    val aspectRatio: String = "9:16",
)
