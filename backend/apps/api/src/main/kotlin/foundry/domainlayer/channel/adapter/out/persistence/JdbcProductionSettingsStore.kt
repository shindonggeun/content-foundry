package foundry.domainlayer.channel.adapter.out.persistence

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.ProductionMode
import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.LocalTime
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val SELECT_SETTINGS = """
    SELECT s.*, array_to_string(s.production_mode_priority, ',') AS modes, c.zone_id
    FROM channel_production_settings s JOIN channels c ON c.id = s.channel_id
"""

private const val SELECT_BY_CHANNEL = "$SELECT_SETTINGS WHERE s.channel_id = :channelId"

/** `channel_production_settings` */
@Repository
class JdbcProductionSettingsStore(private val jdbc: JdbcClient) : ProductionSettingsStore {
    override fun findCurrent(channelId: UUID): ProductionSettings? = jdbc
        .sql("$SELECT_BY_CHANNEL ORDER BY s.version DESC LIMIT 1")
        .param("channelId", channelId)
        .query { rs, _ -> rs.toSettings() }
        .optional().getOrNull()

    override fun find(channelId: UUID, version: Int): ProductionSettings? = jdbc
        .sql("$SELECT_BY_CHANNEL AND s.version = :version")
        .param("channelId", channelId)
        .param("version", version)
        .query { rs, _ -> rs.toSettings() }
        .optional().getOrNull()

    /** 버전을 먼저 고른다. 시각을 먼저 보면 예약을 끈 채널에서 켜 두었던 옛 버전이 나온다. */
    override fun findWithDiscoveryTime(): List<ProductionSettings> = jdbc
        .sql(
            """
            $SELECT_SETTINGS
            WHERE s.version = (SELECT max(version) FROM channel_production_settings WHERE channel_id = s.channel_id)
              AND s.discovery_time IS NOT NULL AND c.archived_at IS NULL
            """,
        )
        .query { rs, _ -> rs.toSettings() }
        .list()

    /** 다른 트랜잭션이 같은 버전을 쓰는 중이면 끝날 때까지 기다린다. */
    override fun insert(channelId: UUID, version: Int, values: ProductionSettingsValues, actorId: UUID): Boolean = jdbc
        .sql(
            """
            INSERT INTO channel_production_settings
                (channel_id, version, voice_id, caption_preset_id, target_duration_seconds, target_scene_count,
                 production_mode_priority, discovery_time, daily_topic_count, default_publish_time, default_video_tool,
                 voice_source, created_by)
            VALUES (:channelId, :version, :voiceId, :captionPresetId, :duration, :sceneCount,
                    string_to_array(:modes, ','), :discoveryTime, :dailyTopicCount, :publishTime, :videoTool, :voiceSource, :actorId)
            ON CONFLICT (channel_id, version) DO NOTHING
            """,
        )
        .param("channelId", channelId)
        .param("version", version)
        .param("voiceId", values.voiceId)
        .param("captionPresetId", values.captionPresetId)
        .param("duration", values.targetDurationSeconds)
        .param("sceneCount", values.targetSceneCount)
        .param("modes", values.productionModePriority.joinToString(","))
        .param("discoveryTime", values.discoveryTime)
        .param("dailyTopicCount", values.dailyTopicCount)
        .param("publishTime", values.defaultPublishTime)
        .param("videoTool", values.defaultVideoTool.name)
        .param("voiceSource", values.chosenVoiceSource?.name)
        .param("actorId", actorId)
        .update() == 1

    private fun ResultSet.toSettings() = ProductionSettings(
        channelId = uuid("channel_id"),
        version = getInt("version"),
        values = ProductionSettingsValues(
            defaultVideoTool = VideoTool.valueOf(getString("default_video_tool")),
            voiceId = getString("voice_id"),
            captionPresetId = getString("caption_preset_id"),
            targetDurationSeconds = getInt("target_duration_seconds"),
            targetSceneCount = getInt("target_scene_count"),
            productionModePriority = getString("modes").split(",").map(ProductionMode::valueOf),
            discoveryTime = getObject("discovery_time", LocalTime::class.java),
            dailyTopicCount = getInt("daily_topic_count"),
            defaultPublishTime = getObject("default_publish_time", LocalTime::class.java),
            chosenVoiceSource = getString("voice_source")?.let(VoiceSource::valueOf),
        ),
        zoneId = getString("zone_id"),
        usingDefaults = getObject("created_by") == null,
        updatedAt = instant("created_at"),
    )
}
