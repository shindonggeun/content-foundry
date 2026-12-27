package foundry.adapter.persistence

import foundry.application.asset.Asset
import foundry.application.asset.AssetKind
import foundry.application.asset.AssetLocation
import foundry.application.asset.AssetStatus
import foundry.application.asset.AssetStore
import foundry.application.asset.NewAsset
import foundry.application.asset.RightsStatus
import foundry.application.provider.SourceMode
import foundry.application.storage.FinalKey
import foundry.application.storage.TempKey
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val ASSET_COLUMNS =
    "a.id, a.channel_id, a.kind, a.media_type, a.object_key, a.sha256, a.size_bytes, a.duration_ms, a.source_mode, " +
        "a.rights_status, a.source_note, a.status, a.temp_key, a.expires_at, a.ready_at, a.created_at, " +
        "a.expires_at <= CURRENT_TIMESTAMP AS overdue"

/** `assets` */
@Repository
class JdbcAssetStore(private val jdbc: JdbcClient) : AssetStore {
    override fun insert(asset: NewAsset): Asset = jdbc
        .sql(
            """
            INSERT INTO assets AS a
                (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                 rights_status, source_note, status, expires_at)
            VALUES (:id, :channelId, :kind, :mediaType, :objectKey, :sha256, :sizeBytes, :durationMs, :sourceMode,
                    :rightsStatus, :sourceNote, 'PENDING', now() + :ttlSeconds * INTERVAL '1 second')
            RETURNING $ASSET_COLUMNS
            """,
        )
        .param("id", asset.id)
        .param("channelId", asset.channelId)
        .param("kind", asset.kind.name)
        .param("mediaType", asset.mediaType)
        .param("objectKey", asset.objectKey.value)
        .param("sha256", asset.sha256)
        .param("sizeBytes", asset.sizeBytes)
        .param("durationMs", asset.durationMs)
        .param("sourceMode", asset.sourceMode.name)
        .param("rightsStatus", asset.rightsStatus.name)
        .param("sourceNote", asset.sourceNote)
        .param("ttlSeconds", asset.ttl.toSeconds())
        .query { rs, _ -> rs.toAsset() }
        .single()

    override fun findByMember(assetId: UUID, userId: UUID): Asset? = jdbc
        .sql(
            """
            SELECT $ASSET_COLUMNS
            FROM assets a
            JOIN channel_members m ON m.channel_id = a.channel_id AND m.user_id = :userId
            WHERE a.id = :assetId
            """,
        )
        .param("userId", userId)
        .param("assetId", assetId)
        .query { rs, _ -> rs.toAsset() }
        .optional().getOrNull()

    override fun attachUpload(assetId: UUID, key: TempKey): Boolean = jdbc
        .sql(
            """
            UPDATE assets SET temp_key = :key, updated_at = now()
            WHERE id = :assetId AND status = 'PENDING' AND expires_at > now()
            """,
        )
        .param("key", key.value)
        .param("assetId", assetId)
        .update() == 1

    override fun markReady(assetId: UUID): Boolean = jdbc
        .sql(
            """
            UPDATE assets SET status = 'READY', ready_at = now(), updated_at = now()
            WHERE id = :assetId AND status = 'PENDING'
            """,
        )
        .param("assetId", assetId)
        .update() == 1

    override fun recordRights(assetId: UUID, status: RightsStatus) {
        jdbc.sql("UPDATE assets SET rights_status = :status, updated_at = now() WHERE id = :assetId")
            .param("status", status.name)
            .param("assetId", assetId)
            .update()
    }

    override fun expireOverdue(grace: Duration): Int = jdbc
        .sql(
            """
            UPDATE assets SET status = 'EXPIRED', updated_at = now()
            WHERE status = 'PENDING' AND expires_at <= now() - :graceSeconds * INTERVAL '1 second'
            """,
        )
        .param("graceSeconds", grace.toSeconds())
        .update()

    /** 조건을 `status <> 'PENDING'` 으로 적어야 부분 인덱스를 쓴다. */
    override fun findUnpurged(grace: Duration, limit: Int): List<AssetLocation> = jdbc
        .sql(
            """
            SELECT channel_id, id FROM assets
            WHERE status <> 'PENDING' AND temp_purged_at IS NULL
              AND (status = 'EXPIRED' OR ready_at <= now() - :graceSeconds * INTERVAL '1 second')
            ORDER BY updated_at
            LIMIT :limit
            """,
        )
        .param("graceSeconds", grace.toSeconds())
        .param("limit", limit)
        .query { rs, _ -> AssetLocation(rs.uuid("channel_id"), rs.uuid("id")) }
        .list()

    override fun markPurged(assetId: UUID) {
        jdbc.sql("UPDATE assets SET temp_purged_at = now(), updated_at = now() WHERE id = :assetId")
            .param("assetId", assetId)
            .update()
    }

    override fun deferPurge(assetId: UUID) {
        jdbc.sql("UPDATE assets SET updated_at = now() WHERE id = :assetId").param("assetId", assetId).update()
    }

    private fun ResultSet.toAsset() = Asset(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        kind = AssetKind.valueOf(getString("kind")),
        mediaType = getString("media_type"),
        objectKey = FinalKey(getString("object_key")),
        sha256 = getString("sha256"),
        sizeBytes = getLong("size_bytes"),
        durationMs = getInt("duration_ms").takeUnless { wasNull() },
        sourceMode = SourceMode.valueOf(getString("source_mode")),
        rightsStatus = RightsStatus.valueOf(getString("rights_status")),
        sourceNote = getString("source_note"),
        status = AssetStatus.valueOf(getString("status")),
        tempKey = getString("temp_key")?.let(::TempKey),
        expiresAt = instant("expires_at"),
        overdue = getBoolean("overdue"),
        readyAt = instantOrNull("ready_at"),
        createdAt = instant("created_at"),
    )
}
