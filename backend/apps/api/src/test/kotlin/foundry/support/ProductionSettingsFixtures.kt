package foundry.support

import foundry.domainlayer.channel.domain.model.ProductionMode
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/** `docs/contracts.md` 에 적은 기본값. */
val defaultSettings = ProductionSettingsValues(
    voiceId = null,
    captionPresetId = "default",
    targetDurationSeconds = 45,
    targetSceneCount = 8,
    productionModePriority = listOf(ProductionMode.IMAGE_CENTRIC),
    discoveryTime = null,
    dailyTopicCount = 1,
    defaultPublishTime = null,
    chosenVoiceSource = null,
)

/** 기본값에서 [changes] 의 필드만 바꾼 요청 본문. */
fun settingsBody(changes: String = "{}"): ObjectNode {
    val body = Contracts.json.readTree(
        """
        {"voiceId":null,"captionPresetId":"default","targetDurationSeconds":45,"targetSceneCount":8,
         "productionModePriority":["IMAGE_CENTRIC"],"discoveryTime":null,"dailyTopicCount":1,"defaultPublishTime":null}
        """,
    ) as ObjectNode
    return body.setAll(Contracts.json.readTree(changes) as ObjectNode) as ObjectNode
}

/**
 * 채널의 지금 제작 설정을 `approvals` 의 열 이름으로 읽은 것. 이 값을 그대로 적은 대본 승인만 저장된다(V30).
 * V36 전의 schema 에서도 읽으므로 `voice_source` 는 없다. 음성 방식을 고른 채널이면 부르는 쪽이 더한다.
 */
fun JdbcClient.approvedSettings(channel: UUID): Map<String, Any?> = sql(
    """
    SELECT version AS production_settings_version, 'Asia/Seoul' AS production_zone_id,
           created_by IS NULL AS production_using_defaults, voice_id, caption_preset_id, target_duration_seconds,
           target_scene_count, production_mode_priority, discovery_time, daily_topic_count, default_publish_time,
           default_video_tool
    FROM channel_production_settings WHERE channel_id = ? ORDER BY version DESC LIMIT 1
    """,
).param(channel).query().singleRow()
