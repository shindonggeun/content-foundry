package foundry.support

import foundry.domainlayer.speech.domain.model.NarrationLine
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/** [line] 을 읽은 음성과 그 파일을 만든 것처럼 넣고 파일 ID 를 돌려준다. */
fun JdbcClient.addNarrationVoice(
    channel: UUID, line: NarrationLine, voiceId: String, durationMs: Int = 700, source: String = "MOCK",
    commercial: Boolean = false, rights: String = "NOT_PUBLISHABLE",
): UUID {
    val asset = UUID.randomUUID()
    sql(
        """
        INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                            rights_status, status, expires_at, ready_at)
        VALUES (?, ?, 'AUDIO', 'audio/wav', ?, ?, 1, ?, ?, ?, 'READY', now() + interval '1 day', now())
        """,
    ).params(asset, channel, "channels/$channel/assets/$asset/original.wav", "a".repeat(64), durationMs, source, rights).update()
    sql(
        """
        INSERT INTO narration_lines (id, channel_id, line_key, voice_id, provider, model, source_mode, commercial_use,
                                     spoken_text, character_count, asset_id, duration_ms)
        VALUES (?, ?, ?, ?, 'FAKE', 'fake', ?, ?, ?, ?, ?, ?)
        """,
    ).params(
        UUID.randomUUID(), channel, line.lineKey, voiceId, source, commercial, line.spokenText,
        line.spokenText.codePointCount(0, line.spokenText.length), asset, durationMs,
    ).update()
    return asset
}
