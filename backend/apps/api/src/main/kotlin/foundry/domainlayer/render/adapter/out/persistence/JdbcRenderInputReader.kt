package foundry.domainlayer.render.adapter.out.persistence

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.domain.model.RenderInput
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** asset 의 `assets` 를 읽기만 한다. */
@Repository
class JdbcRenderInputReader(private val jdbc: JdbcClient) : RenderInputReader {
    override fun find(channelId: UUID, assetIds: Collection<UUID>): List<RenderInput> = jdbc.sql(
        """
        SELECT id, kind, object_key, sha256, size_bytes, duration_ms, source_mode, rights_status
        FROM assets
        WHERE channel_id = :channelId AND id IN (:assetIds) AND status = 'READY'
        """,
    ).param("channelId", channelId).param("assetIds", assetIds).query { rs, _ ->
        RenderInput(
            assetId = rs.uuid("id"),
            kind = AssetKind.valueOf(rs.getString("kind")),
            objectKey = FinalKey(rs.getString("object_key")),
            sha256 = rs.getString("sha256"),
            sizeBytes = rs.getLong("size_bytes"),
            durationMs = rs.getInt("duration_ms").takeUnless { rs.wasNull() },
            sourceMode = SourceMode.valueOf(rs.getString("source_mode")),
            rightsStatus = RightsStatus.valueOf(rs.getString("rights_status")),
        )
    }.list()
}
