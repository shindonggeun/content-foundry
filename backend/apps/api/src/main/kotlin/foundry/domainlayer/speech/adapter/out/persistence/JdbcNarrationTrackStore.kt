package foundry.domainlayer.speech.adapter.out.persistence

import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.domain.model.NarrationLine
import foundry.domainlayer.speech.domain.model.NarrationScene
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `narration_tracks`, `narration_track_lines`. 장면은 content 의 `scenes` 를 읽기만 한다. */
@Repository
class JdbcNarrationTrackStore(private val jdbc: JdbcClient) : NarrationTrackStore {
    override fun findScenes(channelId: UUID, revisionId: UUID): List<NarrationScene> = jdbc
        .sql("SELECT id, seq, caption, narration FROM scenes WHERE channel_id = ? AND revision_id = ? ORDER BY seq")
        .params(channelId, revisionId)
        .query { rs, _ -> NarrationScene(rs.uuid("id"), rs.getInt("seq"), rs.getString("caption"), rs.getString("narration")) }
        .list()

    override fun insertOrFind(channelId: UUID, track: NarrationTrack): UUID {
        val inserted = jdbc.sql(
            """
            INSERT INTO narration_tracks
                (id, channel_id, revision_id, script_approval_id, voice_id, dictionary_version, line_count, input_hash)
            VALUES (:id, :channelId, :revisionId, :approvalId, :voiceId, :dictionaryVersion, :lineCount, :inputHash)
            ON CONFLICT ON CONSTRAINT narration_tracks_input_key DO NOTHING
            """,
        )
            .param("id", track.id)
            .param("channelId", channelId)
            .param("revisionId", track.revisionId)
            .param("approvalId", track.scriptApprovalId)
            .param("voiceId", track.voiceId)
            .param("dictionaryVersion", track.dictionaryVersion)
            .param("lineCount", track.lines.size)
            .param("inputHash", track.inputHash)
            .update() == 1
        if (inserted) {
            insertLines(channelId, track)
            return track.id
        }
        // READ COMMITTED 라서 위에서 기다리는 동안 커밋된 행이 보인다
        return checkNotNull(findId(channelId, track.inputHash))
    }

    override fun findId(channelId: UUID, inputHash: String): UUID? = jdbc
        .sql("SELECT id FROM narration_tracks WHERE channel_id = ? AND input_hash = ?")
        .params(channelId, inputHash).query(UUID::class.java).optional().getOrNull()

    override fun findIds(channelId: UUID, revisionId: UUID, scriptApprovalId: UUID): List<UUID> = jdbc
        .sql("SELECT id FROM narration_tracks WHERE channel_id = ? AND revision_id = ? AND script_approval_id = ?")
        .params(channelId, revisionId, scriptApprovalId).query { rs, _ -> rs.uuid("id") }.list()

    private fun insertLines(channelId: UUID, track: NarrationTrack) {
        val values = track.lines.flatMap {
            listOf(track.id, it.lineNo, channelId, it.sceneId, it.displayText, it.narrationText, it.spokenText, it.lineKey)
        }
        jdbc.sql(
            """
            INSERT INTO narration_track_lines
                (track_id, line_no, channel_id, scene_id, display_text, narration_text, spoken_text, line_key)
            VALUES ${track.lines.joinToString { "(?, ?, ?, ?, ?, ?, ?, ?)" }}
            """,
        ).params(values).update()
    }

    override fun find(channelId: UUID, trackId: UUID): NarrationTrack? {
        val lines = jdbc.sql(
            """
            SELECT line_no, scene_id, display_text, narration_text, spoken_text, line_key
            FROM narration_track_lines WHERE channel_id = ? AND track_id = ? ORDER BY line_no
            """,
        ).params(channelId, trackId).query { rs, _ ->
            NarrationLine.stored(
                rs.getInt("line_no"), rs.uuid("scene_id"), rs.getString("display_text"), rs.getString("narration_text"),
                rs.getString("spoken_text"), rs.getString("line_key"),
            )
        }.list()
        return jdbc.sql(
            """
            SELECT revision_id, script_approval_id, voice_id, dictionary_version
            FROM narration_tracks WHERE channel_id = ? AND id = ?
            """,
        ).params(channelId, trackId).query { rs, _ ->
            NarrationTrack(
                trackId, rs.uuid("revision_id"), rs.uuid("script_approval_id"), rs.getString("voice_id"),
                rs.getObject("dictionary_version", Int::class.javaObjectType), lines,
            )
        }.optional().getOrNull()
    }
}
