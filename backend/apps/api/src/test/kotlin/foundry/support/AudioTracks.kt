package foundry.support

import foundry.domainlayer.audio.domain.model.SoundPlanRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID

/** 30초 영상. 전환 둘과 강조 하나가 있다. */
val sampleSoundRequest = SoundPlanRequest(
    mood = "calm",
    durationMs = 30_000,
    narrationLufs = -16,
    transitionStartsMs = listOf(5000, 12_000),
    emphasisStartsMs = listOf(8000),
)

/** 저장소 없이 `assets` 에만 넣은 파일. */
fun JdbcClient.addAsset(
    channel: UUID,
    kind: String = "AUDIO",
    durationMs: Int? = if (kind == "AUDIO") 60_000 else null,
    status: String = "READY",
    sourceMode: String = "MANUAL_IMPORT",
    mediaType: String = if (kind == "AUDIO") "audio/mpeg" else "image/png",
): UUID = UUID.randomUUID().also {
    val extension = mapOf("audio/mpeg" to "mp3", "audio/wav" to "wav", "image/png" to "png").getValue(mediaType)
    sql(
        """
        INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                            rights_status, status, expires_at, ready_at)
        VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, now() + interval '1 day', CASE WHEN ? = 'READY' THEN now() END)
        """,
    ).params(
        listOf(
            it, channel, kind, mediaType, "channels/$channel/assets/$it/original.$extension", "a".repeat(64), durationMs,
            sourceMode, if (sourceMode == "MOCK") "NOT_PUBLISHABLE" else "REVIEW_REQUIRED", status, status,
        ),
    ).update()
}

/** 등록 값. 음악에서 [music] 으로 바꾼 값만 적고, null 이면 그 필드를 뺀다. */
fun music(vararg changes: Pair<String, Any?>): Map<String, Any?> =
    mapOf("kind" to "MUSIC", "title" to "잔잔한 배경", "mood" to "calm", "bpm" to 90, "loudnessLufs" to -17) + changes

fun effect(purpose: String): Map<String, Any?> =
    mapOf("kind" to "EFFECT", "title" to "짧은 소리", "effectPurpose" to purpose)

fun cleared(evidence: UUID, vararg changes: Pair<String, Any?>): Map<String, Any?> = mapOf(
    "decision" to "CLEARED", "licenseName" to "CC BY 4.0", "source" to "https://example.com/music/1",
    "evidenceAssetId" to "$evidence",
) + changes

fun createAudioTrack(
    port: Int,
    session: TestSession,
    channel: Any,
    asset: Any,
    fields: Map<String, Any?> = music(),
    key: String = randomKey(),
): HttpResponse<String> = request(
    port, "POST", "/api/v1/channels/$channel/audio-tracks", *session.headers, "Idempotency-Key", key,
    body = Contracts.json.writeValueAsString((mapOf("assetId" to "$asset") + fields).filterValues { it != null }),
)

fun confirmRights(
    port: Int,
    session: TestSession,
    track: Any,
    fields: Map<String, Any?> = mapOf("decision" to "NOT_PUBLISHABLE"),
    key: String = randomKey(),
): HttpResponse<String> = request(
    port, "POST", "/api/v1/audio-tracks/$track/rights", *session.headers, "Idempotency-Key", key,
    body = Contracts.json.writeValueAsString(fields.filterValues { it != null }),
)

/** 상태와 `AudioTrack` 스키마를 확인하고 본문을 돌려준다. */
fun HttpResponse<String>.audioTrack(status: Int): JsonNode {
    assertEquals(status, statusCode(), body())
    val body = Contracts.json.readTree(body())
    assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("AudioTrack"), body))
    return body
}

val JsonNode.trackId: UUID get() = UUID.fromString(this["trackId"].asString())

/**
 * 시간이 지나 만료된 `CLEARED` 기록. API 는 지난 만료 시각을 받지 않으므로 직접 넣는다.
 * [expiresAt] 은 SQL 이고, 파일의 `rights_status` 는 바꾸지 않는다.
 */
fun JdbcClient.addClearedUntil(track: UUID, evidence: UUID, user: TestUser, expiresAt: String) {
    sql(
        """
        INSERT INTO audio_track_rights
            (id, channel_id, track_id, seq, decision, license_name, source, evidence_asset_id, expires_at,
             confirmed_by, confirmed_at)
        SELECT gen_random_uuid(), channel_id, id, 1 + (SELECT count(*) FROM audio_track_rights WHERE track_id = t.id),
               'CLEARED', 'CC BY 4.0', 'https://example.com/music/1', ?, $expiresAt, ?, now() - interval '1 day'
        FROM audio_tracks t WHERE id = ?
        """,
    ).params(evidence, user.id, track).update()
}
