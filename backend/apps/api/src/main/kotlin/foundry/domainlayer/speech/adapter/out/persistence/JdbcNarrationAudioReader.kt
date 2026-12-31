package foundry.domainlayer.speech.adapter.out.persistence

import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.speech.application.port.out.NarrationAudioReader
import foundry.domainlayer.speech.domain.model.NarrationAudio
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `narration_lines`. asset 의 `assets` 와 content 의 `scenes` 는 읽기만 한다. */
@Repository
class JdbcNarrationAudioReader(private val jdbc: JdbcClient) : NarrationAudioReader {
    override fun findAudios(channelId: UUID, lineKeys: Set<String>): Map<String, NarrationAudio> = jdbc.sql(
        """
        SELECT n.line_key, n.voice_id, n.spoken_text, n.source_mode, n.commercial_use, n.asset_id, n.duration_ms,
               a.sha256, a.rights_status
        FROM narration_lines n JOIN assets a ON a.channel_id = n.channel_id AND a.id = n.asset_id
        WHERE n.channel_id = :channelId AND n.line_key IN (:lineKeys)
        """,
    ).param("channelId", channelId).param("lineKeys", lineKeys).query { rs, _ ->
        NarrationAudio(
            rs.getString("line_key"), rs.getString("voice_id"), rs.getString("spoken_text"),
            SourceMode.valueOf(rs.getString("source_mode")), rs.getBoolean("commercial_use"), rs.uuid("asset_id"),
            rs.getInt("duration_ms"), rs.getString("sha256"), RightsStatus.valueOf(rs.getString("rights_status")),
        )
    }.list().associateBy { it.lineKey }

    override fun findSceneDurations(channelId: UUID, revisionId: UUID): Map<UUID, Int> = jdbc
        .sql("SELECT id, duration_ms FROM scenes WHERE channel_id = ? AND revision_id = ? ORDER BY seq")
        .params(channelId, revisionId)
        .query { rs, _ -> rs.uuid("id") to rs.getInt("duration_ms") }
        .list().toMap()
}
