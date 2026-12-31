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

/** 영상에 넣을 목소리가 어디서 오는지. 음색이나 공급사를 고르는 값이 아니다. */
enum class VoiceSource {
    /** 가져온 장면 영상에 든 목소리. 앱은 음성을 만들지 않는다 */
    SCENE_VIDEO,

    /** 앱이 승인한 대본을 읽어 만드는 음성 */
    APP_SPEECH,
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

/** 공급사의 음색 이름이 아니라 우리가 붙인 ID 다. `fake-ko` 는 가짜 공급사의 것이다. */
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
    /** 운영자가 고른 음성 방식. 저장하고 옮길 때만 쓰고 판단은 [voiceSource] 로 한다. 읽지 않은 값이 null 이 되지 않게 기본값을 두지 않는다. */
    val chosenVoiceSource: VoiceSource?,
    val defaultVideoTool: VideoTool = VideoTool.MUSE,
) {
    /**
     * 이 설정의 음성 방식. 고른 적이 없으면 음색이 있을 때만 앱이 만든다. 이 해석은 여기 한 곳에만 둔다.
     * V36 의 `narration_tracks_follow_approval` 이 같은 뜻을 쓴다.
     */
    val voiceSource: VoiceSource
        get() = chosenVoiceSource ?: if (voiceId == null) VoiceSource.SCENE_VIDEO else VoiceSource.APP_SPEECH

    /** 이 설정으로 승인하면 음성을 얻을 길이 없는 이유. 없으면 null. 음색은 나중에 골라도 되므로 저장할 때는 보지 않는다. */
    fun voiceProblem(): String? = if (voiceSource == VoiceSource.APP_SPEECH && voiceId !in VOICE_IDS) {
        "앱이 음성을 만드는 방식인데 등록된 음색이 없습니다. 제작 설정에서 음색을 고르거나 음성 방식을 바꿔 주세요"
    } else {
        null
    }

    /**
     * [approved] 로 승인한 대본과 목소리가 같은지. 음색은 앱이 음성을 만들 때만 견준다. 이 비교는 여기 한 곳에만 둔다.
     * 설정을 적지 않은 승인(null)은 무엇으로 승인했는지 몰라 다른 것으로 본다.
     */
    fun hasSameVoice(approved: ProductionSettingsValues?): Boolean =
        approved != null && voiceSource == approved.voiceSource &&
            (voiceSource != VoiceSource.APP_SPEECH || voiceId == approved.voiceId)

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
