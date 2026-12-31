package foundry.domainlayer.asset.adapter.out.persistence

import foundry.domainlayer.asset.application.port.out.AssetReference
import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.port.out.AssetReferenceReader
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
class JdbcAssetReferenceReader(private val jdbc: JdbcClient) : AssetReferenceReader {
    override fun lockReady(channelId: UUID, assetId: UUID): Boolean {
        // 상위 트랜잭션이 스냅샷을 고정하면 잠금 대기 중 커밋된 참조가 보이지 않는다.
        check(jdbc.sql("SHOW transaction_isolation").query(String::class.java).single() == "read committed")
        // FK 검사의 KEY SHARE와 충돌해야 하므로 NO KEY UPDATE로 약화하지 않는다.
        return jdbc.sql(
            "SELECT id FROM assets WHERE channel_id = ? AND id = ? AND status = 'READY' FOR UPDATE",
        ).params(channelId, assetId).query(UUID::class.java).optional().isPresent
    }

    override fun findReadyReferences(channelId: UUID, assetId: UUID): List<AssetReference>? {
        // 이전 revision과 보관한 콘텐츠도 포함한다. 같은 계획에 같은 효과음이 반복되면 계획 하나로 센다.
        val rows = jdbc.sql(
            """
            WITH target AS (
                SELECT channel_id, id FROM assets
                WHERE channel_id = :channel AND id = :asset AND status = 'READY'
            ), tracks AS (
                SELECT t.channel_id, t.id, t.kind
                FROM target a JOIN audio_tracks t ON t.channel_id = a.channel_id AND t.asset_id = a.id
            ), linked AS (
                SELECT 'SCENE_VIDEO' AS kind, s.id, s.channel_id, s.revision_id
                FROM target a
                JOIN scene_videos v ON v.channel_id = a.channel_id AND v.asset_id = a.id
                JOIN scenes s ON s.channel_id = v.channel_id AND s.id = v.scene_id
                UNION
                SELECT 'SOUND_PLAN', p.id, p.channel_id, p.revision_id
                FROM tracks t
                JOIN sound_plan_items i ON i.channel_id = t.channel_id AND i.track_id = t.id
                JOIN sound_plans p ON p.channel_id = i.channel_id AND p.id = i.plan_id
            ), refs AS (
                SELECT kind, id FROM linked
                UNION ALL
                SELECT kind, id FROM tracks
                UNION ALL
                SELECT 'RIGHTS_EVIDENCE', r.id
                FROM target a JOIN audio_track_rights r ON r.channel_id = a.channel_id AND r.evidence_asset_id = a.id
                UNION ALL
                SELECT 'NARRATION_LINE', n.id
                FROM target a JOIN narration_lines n ON n.channel_id = a.channel_id AND n.asset_id = a.id
                UNION ALL
                SELECT 'CLAIM_EVIDENCE', e.id
                FROM target a JOIN claim_evidence_assets e ON e.channel_id = a.channel_id AND e.asset_id = a.id
                UNION ALL
                SELECT DISTINCT 'SCRIPT_APPROVAL_CONTEXT', a.id
                FROM linked l JOIN approvals a ON a.channel_id = l.channel_id AND a.revision_id = l.revision_id
                WHERE a.kind = 'SCRIPT' AND a.decision = 'APPROVE'
                UNION ALL
                SELECT DISTINCT CASE c.state WHEN 'PUBLISHED' THEN 'PUBLISHED_CONTENT_CONTEXT'
                                      ELSE 'APPROVED_CONTENT_CONTEXT' END, c.id
                FROM linked l JOIN contents c ON c.channel_id = l.channel_id AND c.current_revision_id = l.revision_id
                WHERE c.state IN ('APPROVED', 'PUBLISHED')
            )
            SELECT r.kind, r.id FROM target LEFT JOIN refs r ON TRUE ORDER BY r.kind, r.id
            """,
        ).param("channel", channelId).param("asset", assetId)
            .query { rs, _ ->
                rs.getString("kind")?.let { AssetReference(AssetReferenceKind.valueOf(it), rs.uuid("id")) }
            }.list()
        // LEFT JOIN의 빈 쪽은 한 행, 대상 자체가 없으면 0행이다.
        return if (rows.isEmpty()) null else rows.filterNotNull()
    }
}
