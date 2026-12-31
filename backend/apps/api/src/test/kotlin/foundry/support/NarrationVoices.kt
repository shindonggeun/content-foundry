package foundry.support

import foundry.domainlayer.speech.domain.model.NarrationLine
import foundry.global.hash.sha256Hex
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/** 줄 음성으로 넣은 모든 파일의 내용. */
val NARRATION_WAV = "RIFF줄 음성".toByteArray()

/** [line] 을 읽은 음성과 그 파일을 만든 것처럼 넣고 파일 ID 를 돌려준다. 행만 넣는다. 저장소가 필요하면 [NARRATION_WAV] 를 그 자리에 둔다. */
fun JdbcClient.addNarrationVoice(
    channel: UUID, line: NarrationLine, voiceId: String, durationMs: Int = 700, source: String = "MOCK",
    commercial: Boolean = false, rights: String = "NOT_PUBLISHABLE",
): UUID {
    val asset = UUID.randomUUID()
    sql(
        """
        INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                            rights_status, status, expires_at, ready_at)
        VALUES (?, ?, 'AUDIO', 'audio/wav', ?, ?, ?, ?, ?, ?, 'READY', now() + interval '1 day', now())
        """,
    ).params(
        asset, channel, "channels/$channel/assets/$asset/original.wav", sha256Hex(NARRATION_WAV), NARRATION_WAV.size, durationMs,
        source, rights,
    ).update()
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
