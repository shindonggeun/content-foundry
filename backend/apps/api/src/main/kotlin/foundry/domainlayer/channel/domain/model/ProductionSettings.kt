package foundry.domainlayer.channel.domain.model

import java.time.Instant
import java.time.LocalTime
import java.util.UUID

enum class VideoTool(val enabled: Boolean) {
    MUSE(true),
    GOOGLE_FLOW(true),
    OFFICIAL_API(false),
    SELF_HOSTED(false),
}

/** 제작 방식. 공급사를 고르는 값이 아니다. */
enum class ProductionMode {
    /** 이미지와 움직임 효과 */
    IMAGE_CENTRIC,

    /** AI 영상 장면을 섞는다 */
    AI_VIDEO_INCLUDED,
}

/** `workers/render/src/caption-presets.json` 의 id 와 같아야 한다. */
val CAPTION_PRESET_IDS = setOf("default", "test-outline")

/** 공급사의 음색 이름이 아니라 우리가 붙인 ID 다. `fake-ko` 는 #51 이 만들 가짜 음성 공급사의 것이다. */
val VOICE_IDS = setOf("fake-ko")

/** 운영자가 정하는 값. 시각은 채널 시간대의 벽시계 시각이다. null 은 고르지 않았다는 뜻이다. */
data class ProductionSettingsValues(
    val voiceId: String?,
    val captionPresetId: String,
    val targetDurationSeconds: Int,
    val targetSceneCount: Int,
    /** 앞에서부터 시도한다. 여기 없는 방식은 쓰지 않는다. */
    val productionModePriority: List<ProductionMode>,
    val discoveryTime: LocalTime?,
    val dailyTopicCount: Int,
    val defaultPublishTime: LocalTime?,
    val defaultVideoTool: VideoTool = VideoTool.MUSE,
) {
    /** 형식은 맞지만 저장할 수 없는 이유. 필드 이름별로 답한다. 필드 하나의 범위는 컨트롤러와 DB 가 본다. */
    fun problems(): Map<String, String> = buildMap {
        if (!defaultVideoTool.enabled) put("defaultVideoTool", "꺼진 영상 도구입니다")
        if (voiceId != null && voiceId !in VOICE_IDS) put("voiceId", "등록되지 않은 음색입니다")
        if (captionPresetId !in CAPTION_PRESET_IDS) put("captionPresetId", "등록되지 않은 자막 프리셋입니다")
        if (targetDurationSeconds !in targetSceneCount * 3..targetSceneCount * 15) {
            put("targetSceneCount", "장면 하나의 평균이 3~15초여야 합니다")
        }
    }
}

class ProductionSettings(
    val channelId: UUID,
    val version: Int,
    val values: ProductionSettingsValues,
    /** 채널의 현재 시간대. 버전에 묶이지 않는다. */
    val zoneId: String,
    /** 운영자가 저장한 적이 없다. */
    val usingDefaults: Boolean,
    val updatedAt: Instant,
)
