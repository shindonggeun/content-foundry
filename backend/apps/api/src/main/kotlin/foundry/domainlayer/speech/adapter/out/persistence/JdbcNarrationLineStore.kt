package foundry.domainlayer.speech.adapter.out.persistence

import foundry.domainlayer.provider.domain.model.speechCharacters
import foundry.domainlayer.speech.application.port.out.NarrationLineStore
import foundry.domainlayer.speech.domain.model.NarrationRecording
import foundry.domainlayer.speech.domain.model.SpeechVoice
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `narration_lines` */
@Repository
class JdbcNarrationLineStore(private val jdbc: JdbcClient) : NarrationLineStore {
    override fun find(channelId: UUID, lineKey: String): NarrationRecording? = jdbc
        .sql("SELECT id, asset_id, voice_id, spoken_text, duration_ms FROM narration_lines WHERE channel_id = ? AND line_key = ?")
        .params(channelId, lineKey)
        .query { rs, _ ->
            NarrationRecording(
                rs.uuid("id"), rs.uuid("asset_id"), rs.getString("voice_id"), rs.getString("spoken_text"), rs.getInt("duration_ms"),
            )
        }
        .optional().getOrNull()

    override fun insert(channelId: UUID, voice: SpeechVoice, recording: NarrationRecording) {
        jdbc.sql(
            """
            INSERT INTO narration_lines
                (id, channel_id, line_key, voice_id, provider, model, source_mode, commercial_use, spoken_text,
                 character_count, asset_id, duration_ms)
            VALUES (:id, :channelId, :lineKey, :voiceId, :provider, :model, :sourceMode, :commercialUse, :spokenText,
                    :characterCount, :assetId, :durationMs)
            """,
        )
            .param("id", recording.id)
            .param("channelId", channelId)
            .param("lineKey", voice.lineKey(recording.spokenText))
            .param("voiceId", voice.id)
            .param("provider", voice.provider)
            .param("model", voice.model)
            .param("sourceMode", voice.sourceMode.name)
            .param("commercialUse", voice.commercialUse)
            .param("spokenText", recording.spokenText)
            .param("characterCount", speechCharacters(recording.spokenText))
            .param("assetId", recording.assetId)
            .param("durationMs", recording.durationMs)
            .update()
    }
}
