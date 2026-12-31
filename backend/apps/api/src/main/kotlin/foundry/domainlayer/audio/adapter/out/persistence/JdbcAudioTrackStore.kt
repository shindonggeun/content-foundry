package foundry.domainlayer.audio.adapter.out.persistence

import foundry.domainlayer.audio.application.port.out.AudioTrackStore
import foundry.domainlayer.audio.domain.model.AudioTrack
import foundry.domainlayer.audio.domain.model.AudioTrackKind
import foundry.domainlayer.audio.domain.model.EffectPurpose
import foundry.domainlayer.audio.domain.model.NewAudioTrack
import foundry.domainlayer.audio.domain.model.NewRights
import foundry.domainlayer.audio.domain.model.RightsDecision
import foundry.domainlayer.audio.domain.model.RightsRecord
import foundry.domainlayer.audio.domain.model.TrackPosition
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `audio_tracks` 를 `t` 로 두고 붙인다. 마지막 권리 기록이 없으면 `r` 의 모든 컬럼이 NULL 이다. */
internal const val LATEST_RIGHTS =
    "LEFT JOIN LATERAL (SELECT * FROM audio_track_rights WHERE track_id = t.id ORDER BY seq DESC LIMIT 1) r ON TRUE"

/** [toRightsOrNull] 이 읽는 컬럼. 만료를 볼 시각은 조회마다 달라 `expired` 는 따로 더한다. */
internal const val RIGHTS_COLUMNS =
    "r.id AS rights_id, r.seq, r.decision, r.license_name, r.source, r.attribution_text, r.evidence_asset_id, " +
        "r.expires_at, r.note, r.confirmed_by, r.confirmed_at"

private const val TRACK_COLUMNS =
    "t.id, t.channel_id, t.asset_id, t.kind, t.title, t.mood, t.bpm, t.loudness_lufs, t.effect_purpose, t.created_at, " +
        "a.duration_ms, a.source_mode, $RIGHTS_COLUMNS, r.expires_at <= statement_timestamp() AS expired"

/** `audio_tracks` 나, 방금 쓴 행을 담은 CTE 를 `t` 로 두고 붙인다. */
private const val TRACK_JOINS = "JOIN assets a ON a.id = t.asset_id $LATEST_RIGHTS"

/** 모든 트랙보다 앞. PostgreSQL 은 UUID 를 부호 없이 비교하므로 모든 비트가 1 인 값이 가장 크다. */
private val START = TrackPosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))

/** `audio_tracks`, `audio_track_rights` */
@Repository
class JdbcAudioTrackStore(private val jdbc: JdbcClient) : AudioTrackStore {
    override fun insert(id: UUID, channelId: UUID, track: NewAudioTrack): AudioTrack? = jdbc
        .sql(
            """
            WITH t AS (
                INSERT INTO audio_tracks
                    (id, channel_id, asset_id, kind, title, mood, bpm, loudness_lufs, effect_purpose)
                SELECT :id, channel_id, id, :kind, :title, :mood, :bpm, :loudnessLufs, :effectPurpose
                FROM assets a
                WHERE id = :assetId AND channel_id = :channelId AND kind = 'AUDIO' AND status = 'READY'
                    -- 줄 음성은 파일과 한 트랜잭션에 저장하므로 READY 인데 아직 줄이 없는 때는 없다
                    AND NOT EXISTS (
                        SELECT 1 FROM narration_lines n WHERE n.channel_id = a.channel_id AND n.asset_id = a.id)
                FOR KEY SHARE
                ON CONFLICT (asset_id) DO NOTHING
                RETURNING *
            )
            SELECT $TRACK_COLUMNS FROM t $TRACK_JOINS
            """,
        )
        .param("id", id)
        .param("assetId", track.assetId)
        .param("channelId", channelId)
        .param("kind", track.kind.name)
        .param("title", track.title)
        .param("mood", track.mood)
        .param("bpm", track.bpm)
        .param("loudnessLufs", track.loudnessLufs)
        .param("effectPurpose", track.effectPurpose?.name)
        .query { rs, _ -> rs.toTrack() }
        .optional().getOrNull()

    override fun isRegistered(channelId: UUID, assetId: UUID): Boolean =
        exists("SELECT 1 FROM audio_tracks WHERE channel_id = ? AND asset_id = ?", channelId, assetId)

    override fun isNarration(channelId: UUID, assetId: UUID): Boolean =
        exists("SELECT 1 FROM narration_lines WHERE channel_id = ? AND asset_id = ?", channelId, assetId)

    override fun findByMember(trackId: UUID, userId: UUID): AudioTrack? = jdbc
        .sql(
            """
            SELECT $TRACK_COLUMNS FROM audio_tracks t $TRACK_JOINS
            JOIN channel_members m ON m.channel_id = t.channel_id AND m.user_id = :userId
            WHERE t.id = :trackId
            """,
        )
        .param("trackId", trackId)
        .param("userId", userId)
        .query { rs, _ -> rs.toTrack() }
        .optional().getOrNull()

    override fun findByChannel(
        channelId: UUID,
        kind: AudioTrackKind?,
        after: TrackPosition?,
        limit: Int,
    ): List<AudioTrack> = jdbc
        .sql(
            """
            SELECT $TRACK_COLUMNS FROM audio_tracks t $TRACK_JOINS
            WHERE t.channel_id = :channelId
              AND (CAST(:kind AS varchar) IS NULL OR t.kind = :kind)
              AND (t.created_at, t.id) < (:afterCreatedAt, :afterId)
            ORDER BY t.created_at DESC, t.id DESC
            LIMIT :limit
            """,
        )
        .param("channelId", channelId)
        .param("kind", kind?.name)
        .param("afterCreatedAt", (after ?: START).createdAt.atOffset(ZoneOffset.UTC))
        .param("afterId", (after ?: START).id)
        .param("limit", limit)
        .query { rs, _ -> rs.toTrack() }
        .list()

    /**
     * 부르는 쪽이 권리 판정을 옮겨 적을 `assets` 행을 잠근 뒤 새 문장으로 읽는다. 조인에 잠금을 바로 붙이면 앞 트랜잭션을 기다린 경우
     * 권리 기록이 기다리기 전의 것이라 같은 `seq` 를 매긴다.
     */
    override fun lock(channelId: UUID, trackId: UUID): AudioTrack? {
        jdbc.sql(
            """
            SELECT a.id FROM assets a JOIN audio_tracks t ON t.asset_id = a.id
            WHERE t.id = :trackId AND t.channel_id = :channelId
            FOR NO KEY UPDATE OF a
            """,
        )
            .param("trackId", trackId)
            .param("channelId", channelId)
            .query { rs, _ -> rs.uuid("id") }
            .optional().getOrNull() ?: return null
        return find(trackId)
    }

    override fun isEvidence(channelId: UUID, assetId: UUID): Boolean = jdbc.sql(
        """
        SELECT id FROM assets
        WHERE channel_id = ? AND id = ? AND kind = 'IMAGE' AND status = 'READY' AND source_mode <> 'MOCK'
        FOR KEY SHARE
        """,
    ).params(channelId, assetId).query(UUID::class.java).optional().isPresent

    /** 앞 트랜잭션을 기다렸으면 `now()` 는 앞 기록보다 이르다. 만료와 기록 시각은 잠근 뒤의 시각 하나로 정한다. */
    override fun appendRights(track: AudioTrack, rights: NewRights, actorId: UUID): AudioTrack? {
        val inserted = jdbc
            .sql(
                """
                WITH clock AS MATERIALIZED (SELECT clock_timestamp() AS at)
                INSERT INTO audio_track_rights
                    (id, channel_id, track_id, seq, decision, license_name, source, attribution_text,
                     evidence_asset_id, expires_at, note, confirmed_by, confirmed_at)
                SELECT :id, :channelId, :trackId, :seq, :decision, :licenseName, :source, :attributionText,
                       :evidenceAssetId, CAST(:expiresAt AS timestamptz), :note, :actorId, at
                FROM clock WHERE CAST(:expiresAt AS timestamptz) IS NULL OR CAST(:expiresAt AS timestamptz) > at
                """,
            )
            .param("id", UUID.randomUUID())
            .param("channelId", track.channelId)
            .param("trackId", track.id)
            .param("seq", (track.rights?.seq ?: 0) + 1)
            .param("decision", rights.decision.name)
            .param("licenseName", rights.licenseName)
            .param("source", rights.source)
            .param("attributionText", rights.attributionText)
            .param("evidenceAssetId", rights.evidenceAssetId)
            .param("expiresAt", rights.expiresAt?.atOffset(ZoneOffset.UTC))
            .param("note", rights.note)
            .param("actorId", actorId)
            .update()
        return if (inserted == 0) null else find(track.id)
    }

    override fun findUsable(channelId: UUID, kind: AudioTrackKind): List<AudioTrack> = jdbc
        .sql(
            """
            SELECT $TRACK_COLUMNS FROM audio_tracks t $TRACK_JOINS
            WHERE t.channel_id = :channelId AND t.kind = :kind
              AND r.decision = 'CLEARED' AND (r.expires_at IS NULL OR r.expires_at > statement_timestamp())
            """,
        )
        .param("channelId", channelId)
        .param("kind", kind.name)
        .query { rs, _ -> rs.toTrack() }
        .list()

    private fun find(trackId: UUID): AudioTrack =
        jdbc.sql("SELECT $TRACK_COLUMNS FROM audio_tracks t $TRACK_JOINS WHERE t.id = :trackId")
            .param("trackId", trackId)
            .query { rs, _ -> rs.toTrack() }
            .single()

    private fun exists(query: String, vararg params: Any): Boolean =
        jdbc.sql("SELECT EXISTS ($query)").params(*params).query(Boolean::class.java).single()

    private fun ResultSet.toTrack() = AudioTrack(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        assetId = uuid("asset_id"),
        kind = AudioTrackKind.valueOf(getString("kind")),
        title = getString("title"),
        mood = getString("mood"),
        bpm = getInt("bpm").takeUnless { wasNull() },
        loudnessLufs = getInt("loudness_lufs").takeUnless { wasNull() },
        effectPurpose = getString("effect_purpose")?.let(EffectPurpose::valueOf),
        durationMs = getInt("duration_ms"),
        sourceMode = SourceMode.valueOf(getString("source_mode")),
        createdAt = instant("created_at"),
        rights = toRightsOrNull(),
    )
}

/** [RIGHTS_COLUMNS] 와 `expired` 를 읽는다. 권리 기록이 없으면 null. */
internal fun ResultSet.toRightsOrNull(): RightsRecord? {
    if (getObject("rights_id") == null) return null
    return RightsRecord(
        id = uuid("rights_id"),
        seq = getInt("seq"),
        decision = RightsDecision.valueOf(getString("decision")),
        licenseName = getString("license_name"),
        source = getString("source"),
        attributionText = getString("attribution_text"),
        evidenceAssetId = getObject("evidence_asset_id", UUID::class.java),
        expiresAt = instantOrNull("expires_at"),
        note = getString("note"),
        confirmedBy = uuid("confirmed_by"),
        confirmedAt = instant("confirmed_at"),
        // 기한이 없으면 NULL 이고 false 로 읽힌다
        expired = getBoolean("expired"),
    )
}
