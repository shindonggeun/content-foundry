package foundry.domainlayer.asset.adapter.out.persistence

import foundry.domainlayer.asset.application.port.out.AssetDeletionStore
import foundry.domainlayer.asset.application.port.out.AssetPurge
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration
import java.util.UUID

@Repository
class JdbcAssetDeletionStore(private val jdbc: JdbcClient) : AssetDeletionStore {
    override fun removeReady(channelId: UUID, assetId: UUID, grace: Duration): Boolean = jdbc.sql(
        """
        WITH removed AS (
            DELETE FROM assets
            WHERE channel_id = :channelId AND id = :assetId AND status = 'READY' AND source_mode = 'MANUAL_IMPORT'
            RETURNING id, channel_id, object_key, expires_at
        )
        INSERT INTO asset_deletions (asset_id, channel_id, object_key, purge_after)
        SELECT id, channel_id, object_key, GREATEST(now(), expires_at + :grace * INTERVAL '1 second')
        FROM removed
        """,
    ).param("channelId", channelId).param("assetId", assetId).param("grace", grace.seconds).update() == 1

    override fun due(limit: Int): List<AssetPurge> = jdbc.sql(
        """
        SELECT asset_id, channel_id, object_key FROM asset_deletions
        WHERE purged_at IS NULL AND purge_after <= now()
        ORDER BY purge_after, asset_id LIMIT :limit
        """,
    ).param("limit", limit).query { rs, _ ->
        AssetPurge(rs.uuid("asset_id"), rs.uuid("channel_id"), FinalKey(rs.getString("object_key")))
    }.list()

    override fun markPurged(assetId: UUID) {
        jdbc.sql("UPDATE asset_deletions SET purged_at = now() WHERE asset_id = :assetId AND purged_at IS NULL")
            .param("assetId", assetId).update()
    }

    override fun deferPurge(assetId: UUID, delay: Duration) {
        jdbc.sql(
            """
            UPDATE asset_deletions SET purge_after = now() + :delay * INTERVAL '1 second'
            WHERE asset_id = :assetId AND purged_at IS NULL
            """,
        ).param("assetId", assetId).param("delay", delay.seconds).update()
    }
}
