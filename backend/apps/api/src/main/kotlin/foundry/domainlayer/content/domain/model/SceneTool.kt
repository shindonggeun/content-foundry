package foundry.domainlayer.content.domain.model

import foundry.domainlayer.channel.domain.model.VideoTool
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

    fun prompt(scene: SceneDraft): VideoPrompt {
        val info = videoTools.getValue(tool)
        val visual = scene.videoPrompt ?: scene.imagePrompt
        val problem = info.problem(scene.durationMs) ?: when {
            visual.isNullOrBlank() -> "장면에 영상 또는 이미지 설명을 적어 주세요"
            !safeVisual.matches(visual) || sensitive.containsMatchIn(visual) ->
                "주소나 인증 정보 없이 장면 설명만 적어 주세요"
            else -> null
        }
        val text = if (problem == null) {
            val style = if (tool == VideoTool.MUSE) "720×1280, 24 fps." else "One continuous shot."
            "${info.name} · Vertical 9:16, ${scene.durationMs} ms, no audio. $style\n" +
                "$visual\nNo text, captions, subtitles, letters, numbers, logos, narration or overlays. Leave subtitle safe areas."
        } else null
        return VideoPrompt(this, scene.durationMs, text, problem)
    }
}

// 자유 입력은 주소 구분자, 점으로 이은 호스트, 긴 불투명 식별자 등을 그대로 내보내지 않는다.
private val safeVisual = Regex("""[가-힣a-zA-Z0-9 ,.!?()'-]+""")
private val sensitive = Regex(
    """(?i)\.(?=\S)|[a-z0-9-]{24}|localhost|bearer|password|secret|token|api[ -]?key|sk-|토큰|비밀번호""",
)

data class VideoPrompt(
    val selection: SceneTool,
    val durationMs: Int,
    val text: String?,
    val problem: String?,
    val aspectRatio: String = "9:16",
    val audio: Boolean = false,
)
