package foundry.domainlayer.content.domain.model

import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import java.util.UUID

/** 운영자가 확인한 영상의 표시 크기, 길이, 도구, 화면에 보이는 워터마크 여부와 소리. API 는 파일을 분석하지 않는다. */
data class SceneVideo(
    val assetId: UUID,
    val tool: VideoTool,
    val visibleWatermark: Boolean,
    val width: Int,
    val height: Int,
    val durationMs: Int,
    /** 이 파일에 소리가 있다. */
    val hasAudio: Boolean,
    /** 이 파일의 목소리를 듣고 장면의 내레이션과 같다고 확인했다. */
    val voiceChecked: Boolean,
) {
    val isVertical: Boolean get() = width.toLong() * 16 == height.toLong() * 9

    /** 완성본이 이 영상의 소리를 쓰는가. 확인하지 않은 소리는 쓰지 않는다. */
    fun includeSourceAudio(source: VoiceSource): Boolean =
        source == VoiceSource.SCENE_VIDEO && hasAudio && voiceChecked
}

/** 연결을 바꾸는 요청. 소리를 모르는 이전 화면은 [hasAudio] 와 [voiceChecked] 를 보내지 않으며 그때는 null 이다. */
class SceneVideoInput(
    private val assetId: UUID,
    private val tool: VideoTool,
    private val visibleWatermark: Boolean,
    private val width: Int,
    private val height: Int,
    private val durationMs: Int,
    private val hasAudio: Boolean?,
    private val voiceChecked: Boolean?,
) {
    /**
     * 저장할 연결. 보내지 않은 소리의 기록은 [saved] 와 파일이 같을 때만 이어진다. 다른 파일은 아직 듣지 않은 것이다.
     * 소리가 없다고 고치면서 확인을 보내지 않으면 확인도 함께 거둔다.
     */
    fun over(saved: SceneVideo?): SceneVideo {
        val same = saved?.takeIf { it.assetId == assetId }
        val audio = hasAudio ?: (same?.hasAudio == true)
        val checked = voiceChecked ?: (audio && same?.voiceChecked == true)
        return SceneVideo(assetId, tool, visibleWatermark, width, height, durationMs, audio, checked)
    }
}

class SceneVideoStatus(
    val sceneId: UUID,
    val seq: Int,
    val durationMs: Int,
    val video: SceneVideo?,
    /** 운영자가 이 장면의 연결을 푼 뒤 새 영상을 연결하지 않았다. */
    val remake: Boolean,
) {
    val ready: Boolean get() = video != null
}

class RevisionSceneVideos(
    val channelId: UUID,
    val revisionId: UUID,
    val version: Int,
    val scenes: List<SceneVideoStatus>,
) {
    val remainingScenes: Int get() = scenes.count { !it.ready }
}
