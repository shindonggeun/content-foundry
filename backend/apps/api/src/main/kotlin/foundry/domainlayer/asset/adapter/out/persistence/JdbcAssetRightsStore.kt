package foundry.domainlayer.asset.adapter.out.persistence

import foundry.domainlayer.asset.application.port.out.AssetRightsStore
import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.asset.domain.model.AssetRights
import foundry.domainlayer.asset.domain.model.AssetRightsDecision
import foundry.domainlayer.asset.domain.model.NewAssetRights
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

private const val RIGHTS_COLUMNS =
    "r.id, r.asset_id, r.seq, r.decision, r.tool_name, r.license_name, r.source, r.attribution_text, " +
        "r.evidence_asset_id, r.expires_at, r.note, r.confirmed_by, r.confirmed_at"

/** `asset_rights` 와 `assets.rights_status` */
@Repository
class JdbcAssetRightsStore(private val jdbc: JdbcClient) : AssetRightsStore {
    /** `GREATEST` 는 NULL 을 무시한다. */
    override fun findLatest(channelId: UUID, assetIds: Collection<UUID>, at: Instant?): Map<UUID, AssetRights> {
        if (assetIds.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT DISTINCT ON (r.asset_id) $RIGHTS_COLUMNS,
                    r.expires_at <= GREATEST(CAST(:at AS timestamptz), statement_timestamp()) AS expired
                FROM asset_rights r
                WHERE r.channel_id = :channelId AND r.asset_id IN (:assetIds)
                ORDER BY r.asset_id, r.seq DESC
                """,
            )
            .param("channelId", channelId)
            .param("assetIds", assetIds)
            .param("at", at?.atOffset(ZoneOffset.UTC))
            .query { rs, _ -> rs.uuid("asset_id") to rs.toRights() }
            .list().toMap()
    }

    override fun isEvidence(channelId: UUID, assetId: UUID): Boolean = jdbc.sql(
        """
        SELECT id FROM assets
        WHERE channel_id = ? AND id = ? AND kind = 'IMAGE' AND status = 'READY' AND source_mode = 'MANUAL_IMPORT'
        FOR KEY SHARE
        """,
    ).params(channelId, assetId).query(UUID::class.java).optional().isPresent

    override fun append(asset: Asset, last: AssetRights?, rights: NewAssetRights, actorId: UUID): AssetRights? =
        insert(asset, (last?.seq ?: 0) + 1, rights, actorId)?.also { recordOnFile(asset, it) }

    /** 앞 트랜잭션을 기다렸으면 `now()` 는 앞 기록보다 이르다. 만료와 기록 시각은 잠근 뒤의 시각 하나로 정한다. */
    private fun insert(asset: Asset, seq: Int, rights: NewAssetRights, actorId: UUID): AssetRights? = jdbc
        .sql(
            """
            WITH clock AS MATERIALIZED (SELECT clock_timestamp() AS at)
            INSERT INTO asset_rights AS r
                (id, channel_id, asset_id, seq, decision, tool_name, license_name, source, attribution_text,
                 evidence_asset_id, expires_at, note, confirmed_by, confirmed_at)
            SELECT :id, :channelId, :assetId, :seq, :decision, :toolName, :licenseName, :source, :attributionText,
                   :evidenceAssetId, CAST(:expiresAt AS timestamptz), :note, :actorId, at
            FROM clock WHERE CAST(:expiresAt AS timestamptz) IS NULL OR CAST(:expiresAt AS timestamptz) > at
            RETURNING $RIGHTS_COLUMNS, FALSE AS expired
            """,
        )
        .param("id", UUID.randomUUID())
        .param("channelId", asset.channelId)
        .param("assetId", asset.id)
        .param("seq", seq)
        .param("decision", rights.decision.name)
        .param("toolName", rights.toolName)
        .param("licenseName", rights.licenseName)
        .param("source", rights.source)
        .param("attributionText", rights.attributionText)
        .param("evidenceAssetId", rights.evidenceAssetId)
        .param("expiresAt", rights.expiresAt?.atOffset(ZoneOffset.UTC))
        .param("note", rights.note)
        .param("actorId", actorId)
        .query { rs, _ -> rs.toRights() }
        .optional().getOrNull()

    /** 다른 종류의 권리 상태는 다른 도메인이 정한다. 가져온 영상이 아니면 되돌린다. */
    private fun recordOnFile(asset: Asset, rights: AssetRights) {
        val updated = jdbc.sql(
            """
            UPDATE assets SET rights_status = :status, updated_at = now()
            WHERE channel_id = :channelId AND id = :assetId
              AND kind = 'VIDEO' AND source_mode = 'MANUAL_IMPORT' AND status = 'READY'
            """,
        )
            .param("status", rights.fileStatus.name)
            .param("channelId", asset.channelId)
            .param("assetId", asset.id)
            .update()
        check(updated == 1) { "권리를 기록할 파일이 아닙니다: ${asset.id}" }
    }

    private fun ResultSet.toRights() = AssetRights(
        id = uuid("id"),
        seq = getInt("seq"),
        decision = AssetRightsDecision.valueOf(getString("decision")),
        toolName = getString("tool_name"),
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
