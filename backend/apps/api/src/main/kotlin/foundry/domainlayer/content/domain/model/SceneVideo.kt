package foundry.domainlayer.content.domain.model

import foundry.domainlayer.channel.domain.model.VideoTool
import java.util.UUID

/** 운영자가 확인한 영상의 표시 크기, 길이, 도구와 화면에 보이는 워터마크 여부. */
data class SceneVideo(
    val assetId: UUID,
    val tool: VideoTool,
    val visibleWatermark: Boolean,
    val width: Int,
    val height: Int,
    val durationMs: Int,
) {
    val isVertical: Boolean get() = width.toLong() * 16 == height.toLong() * 9
    val includeSourceAudio: Boolean get() = false
}

class SceneVideoStatus(val sceneId: UUID, val seq: Int, val durationMs: Int, val video: SceneVideo?) {
    val ready: Boolean get() = video != null
}

class RevisionSceneVideos(val revisionId: UUID, val version: Int, val scenes: List<SceneVideoStatus>) {
    val remainingScenes: Int get() = scenes.count { !it.ready }
}
