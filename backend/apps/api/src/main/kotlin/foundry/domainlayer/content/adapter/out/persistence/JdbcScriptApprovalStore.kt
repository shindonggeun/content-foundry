package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.channel.domain.model.ProductionMode
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.port.out.ScriptApprovalStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovedProductionSettings
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.LocalTime
import java.util.UUID

/** `approvals` 의 대본 승인 */
@Repository
class JdbcScriptApprovalStore(private val jdbc: JdbcClient) : ScriptApprovalStore {
    override fun append(
        channelId: UUID,
        revision: RevisionSummary,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
        productionSettings: ApprovedProductionSettings?,
    ): ScriptApproval {
        require((decision == ApprovalDecision.APPROVE) == (productionSettings != null))
        val values = productionSettings?.values
        jdbc.sql(
            """
            INSERT INTO approvals
                (id, channel_id, kind, subject_id, revision_id, subject_version, subject_hash, decision_no, decision,
                 notes, actor_id, trace_id, production_settings_version, production_zone_id, production_using_defaults,
                 voice_id, caption_preset_id, target_duration_seconds, target_scene_count, production_mode_priority,
                 discovery_time, daily_topic_count, default_publish_time, default_video_tool, voice_source)
            SELECT :id, :channelId, 'SCRIPT', :revisionId, :revisionId, :revisionNo, :subjectHash,
                   COALESCE(max(decision_no), 0) + 1, :decision, :notes, :actorId, :traceId,
                   :settingsVersion, :zoneId, :usingDefaults, :voiceId, :captionPresetId, :duration, :sceneCount,
                   string_to_array(:modes, ','), :discoveryTime, :dailyTopicCount, :publishTime, :videoTool, :voiceSource
            FROM approvals WHERE kind = 'SCRIPT' AND subject_id = :revisionId
            """,
        )
            .param("id", UUID.randomUUID())
            .param("channelId", channelId)
            .param("revisionId", revision.id)
            .param("revisionNo", revision.revisionNo)
            .param("subjectHash", subjectHash)
            .param("decision", decision.name)
            .param("notes", notes)
            .param("actorId", actorId)
            .param("traceId", traceId)
            .param("settingsVersion", productionSettings?.version)
            .param("zoneId", productionSettings?.zoneId)
            .param("usingDefaults", productionSettings?.usingDefaults)
            .param("voiceId", values?.voiceId)
            .param("captionPresetId", values?.captionPresetId)
            .param("duration", values?.targetDurationSeconds)
            .param("sceneCount", values?.targetSceneCount)
            .param("modes", values?.productionModePriority?.joinToString(",") { it.name })
            .param("discoveryTime", values?.discoveryTime)
            .param("dailyTopicCount", values?.dailyTopicCount)
            .param("publishTime", values?.defaultPublishTime)
            .param("videoTool", values?.defaultVideoTool?.name)
            .param("voiceSource", values?.chosenVoiceSource?.name)
            .update()
        return findByRevision(channelId, revision.id, limit = 1).single()
    }

    override fun findByRevision(channelId: UUID, revisionId: UUID, limit: Int): List<ScriptApproval> = jdbc
        .sql(
            """
            SELECT a.id, a.subject_hash, a.decision, a.notes, a.decided_at,
                   a.production_settings_version, a.production_zone_id, a.production_using_defaults,
                   a.voice_id, a.caption_preset_id, a.target_duration_seconds, a.target_scene_count,
                   array_to_string(a.production_mode_priority, ',') AS modes, a.discovery_time,
                   a.daily_topic_count, a.default_publish_time, a.default_video_tool, a.voice_source,
                   $REVISION_COLUMNS, c.current_revision_id = r.id AS on_current_revision
            FROM approvals a
            JOIN content_revisions r ON r.id = a.revision_id $CLAIM_SET_JOIN
            JOIN contents c ON c.id = r.content_id
            WHERE a.kind = 'SCRIPT' AND a.subject_id = :revisionId AND a.channel_id = :channelId
            ORDER BY a.decision_no DESC
            LIMIT :limit
            """,
        )
        .param("revisionId", revisionId)
        .param("channelId", channelId)
        .param("limit", limit)
        .query { rs, _ -> rs.toApproval() }
        .list()

    private fun ResultSet.toApproval() = ScriptApproval(
        id = uuid("id"),
        revision = toRevisionSummary(),
        subjectHash = getString("subject_hash"),
        decision = ApprovalDecision.valueOf(getString("decision")),
        notes = getString("notes"),
        decidedAt = instant("decided_at"),
        onCurrentRevision = getBoolean("on_current_revision"),
        productionSettings = approvedSettings(),
    )

    private fun ResultSet.approvedSettings(): ApprovedProductionSettings? {
        val version = getObject("production_settings_version", Int::class.javaObjectType) ?: return null
        return ApprovedProductionSettings(
            version = version,
            zoneId = getString("production_zone_id"),
            usingDefaults = getBoolean("production_using_defaults"),
            values = ProductionSettingsValues(
                voiceId = getString("voice_id"),
                captionPresetId = getString("caption_preset_id"),
                targetDurationSeconds = getInt("target_duration_seconds"),
                targetSceneCount = getInt("target_scene_count"),
                productionModePriority = getString("modes").split(",").map(ProductionMode::valueOf),
                discoveryTime = getObject("discovery_time", LocalTime::class.java),
                dailyTopicCount = getInt("daily_topic_count"),
                defaultPublishTime = getObject("default_publish_time", LocalTime::class.java),
                chosenVoiceSource = getString("voice_source")?.let(VoiceSource::valueOf),
                defaultVideoTool = VideoTool.valueOf(getString("default_video_tool")),
            ),
        )
    }
}
