package foundry.domainlayer.production.domain.model

import foundry.domainlayer.channel.domain.model.VideoTool
import java.util.UUID

/** 제작에 쓸 장면. [clip] 이 null 이면 연결한 영상이 없다. */
data class ProductionScene(
    val id: UUID,
    /** 1부터 연속이다. */
    val seq: Int,
    val approvedMs: Int,
    val caption: String,
    val narration: String,
    val clip: SceneClip?,
)

/** 장면에 연결한 영상. 크기와 길이는 파일에서 잰 것이 아니라 운영자가 확인한 값이다. */
data class SceneClip(
    val assetId: UUID,
    /** 운영자가 이 파일의 목소리를 듣고 확인했다. 파일을 바꾸면 다시 false 다. */
    val voiceChecked: Boolean,
    val tool: VideoTool,
    val visibleWatermark: Boolean,
    val width: Int,
    val height: Int,
    val durationMs: Int,
)
