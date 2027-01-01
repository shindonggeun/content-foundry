package foundry.domainlayer.asset.adapter.out.persistence

import foundry.domainlayer.asset.application.port.out.AssetReference
import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.port.out.AssetReferenceReader
import foundry.domainlayer.asset.application.port.out.ContentAssetReader
import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.AssetPosition
import foundry.domainlayer.asset.domain.model.AssetStatus
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.TempKey
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcAssetReferenceReader(private val jdbc: JdbcClient) : AssetReferenceReader, ContentAssetReader {
    override fun lockReady(channelId: UUID, assetId: UUID): Boolean {
        // 상위 트랜잭션이 스냅샷을 고정하면 잠금 대기 중 커밋된 참조가 보이지 않는다.
        check(jdbc.sql("SHOW transaction_isolation").query(String::class.java).single() == "read committed")
        // FK 검사의 KEY SHARE와 충돌해야 하므로 NO KEY UPDATE로 약화하지 않는다.
        return jdbc.sql(
            "SELECT id FROM assets WHERE channel_id = ? AND id = ? AND status = 'READY' FOR UPDATE",
        ).params(channelId, assetId).query(UUID::class.java).optional().isPresent
    }

    override fun findReadyReferences(channelId: UUID, assetId: UUID): List<AssetReference>? {
        // assets 를 가리키는 외래 키를 모두 읽는다. 새 표를 더하면 AssetReferenceCatalogPostgresTest 도 고친다.
        // 이전 revision과 보관한 콘텐츠도 포함한다. 같은 계획에 같은 효과음이 반복되면 계획 하나로 센다.
        val rows = jdbc.sql(
            """
            WITH target AS (
                SELECT channel_id, id, created_at FROM assets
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
                SELECT 'SCENE_ASSET', s.id
                FROM target a JOIN scene_assets s ON s.channel_id = a.channel_id AND s.asset_id = a.id
                UNION ALL
                SELECT 'RENDER_OUTPUT', r.id
                FROM target a JOIN renders r ON r.channel_id = a.channel_id AND r.asset_id = a.id
                UNION ALL
                SELECT 'RENDER_INPUT_UNVERIFIED', r.id
                FROM target a JOIN LATERAL (
                    SELECT r.id FROM renders r
                    WHERE r.channel_id = a.channel_id AND r.asset_id <> a.id AND r.created_at >= a.created_at
                    ORDER BY r.created_at DESC, r.id LIMIT 1
                ) r ON TRUE
                UNION ALL
                SELECT 'ACTIVE_RENDER', j.id
                FROM target a JOIN LATERAL (
                    SELECT j.id FROM jobs j
                    WHERE j.channel_id = a.channel_id AND j.type = 'RENDER_FINAL'
                      AND j.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
                    ORDER BY j.created_at DESC, j.id LIMIT 1
                ) j ON TRUE
                UNION ALL
                SELECT 'APPROVED_MEDIA_UNVERIFIED', c.id
                FROM target a JOIN LATERAL (
                    SELECT c.id FROM contents c
                    WHERE c.channel_id = a.channel_id AND c.updated_at >= a.created_at
                      AND c.state IN ('RENDERING', 'REVIEW_REQUIRED', 'APPROVED', 'UPLOAD_PRIVATE_PENDING',
                          'PRIVATE_UPLOADED', 'PUBLISH_APPROVAL_REQUIRED', 'SCHEDULED', 'PUBLISHED', 'CORRECTION_REQUIRED')
                      AND NOT EXISTS (SELECT 1 FROM linked l WHERE l.channel_id = c.channel_id
                          AND l.revision_id = c.current_revision_id)
                    ORDER BY c.updated_at DESC, c.id LIMIT 1
                ) c ON TRUE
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

    override fun findReadyByContent(
        channelId: UUID,
        contentId: UUID,
        kind: AssetKind?,
        rightsStatus: RightsStatus?,
        after: AssetPosition?,
        limit: Int,
    ): List<Asset> {
        // IN은 장면이나 제작이 반복 참조해도 파일 하나를 한 번만 고른다.
        // 마지막 CTE에서 목록의 입력만 좁혀 기존 READY 조건, 정렬과 페이지 경계를 그대로 쓴다.
        val start = after ?: AssetPosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))
        return jdbc.sql(
            """
            WITH revisions AS (
                SELECT channel_id, id FROM content_revisions
                WHERE channel_id = :channelId AND content_id = :contentId
            ), runs AS (
                SELECT channel_id, id FROM productions
                WHERE channel_id = :channelId AND content_id = :contentId
            ), tracks AS (
                SELECT t.channel_id, t.id, t.asset_id
                FROM sound_plans p
                JOIN sound_plan_items i ON i.channel_id = p.channel_id AND i.plan_id = p.id
                JOIN audio_tracks t ON t.channel_id = i.channel_id AND t.id = i.track_id
                WHERE p.channel_id = :channelId AND p.content_id = :contentId
            ), linked AS (
                SELECT v.asset_id FROM revisions r
                JOIN scenes s ON s.channel_id = r.channel_id AND s.revision_id = r.id
                JOIN scene_videos v ON v.channel_id = s.channel_id AND v.scene_id = s.id
                UNION ALL
                SELECT a.asset_id FROM runs p
                JOIN scene_assets a ON a.channel_id = p.channel_id AND a.production_id = p.id
                UNION ALL
                SELECT f.asset_id FROM runs p
                JOIN renders f ON f.channel_id = p.channel_id AND f.production_id = p.id
                UNION ALL
                SELECT n.asset_id FROM revisions r
                JOIN narration_tracks t ON t.channel_id = r.channel_id AND t.revision_id = r.id
                JOIN narration_track_lines l ON l.channel_id = t.channel_id AND l.track_id = t.id
                JOIN narration_lines n ON n.channel_id = l.channel_id AND n.line_key = l.line_key
                UNION ALL
                SELECT asset_id FROM tracks
                UNION ALL
                SELECT a.evidence_asset_id FROM tracks t
                JOIN audio_track_rights a ON a.channel_id = t.channel_id AND a.track_id = t.id
                UNION ALL
                SELECT e.asset_id FROM revisions r
                JOIN revision_claims c ON c.channel_id = r.channel_id AND c.revision_id = r.id
                JOIN claim_pack_claims p USING (topic_id, research_revision, claim_id, claim_version)
                JOIN claim_evidence_assets e ON e.channel_id = p.channel_id AND e.topic_id = p.topic_id
                    AND e.research_revision = p.research_revision AND e.claim_position = p.claim_position
                WHERE p.channel_id = c.channel_id
            ), assets AS (
                SELECT * FROM assets WHERE channel_id = :channelId AND id IN (SELECT asset_id FROM linked)
            )
            ${findReadySql(kind, rightsStatus)}
            """,
        ).param("channelId", channelId).param("contentId", contentId)
            .param("kind", kind?.name).param("rightsStatus", rightsStatus?.name)
            .param("afterReadyAt", start.readyAt.atOffset(ZoneOffset.UTC)).param("afterId", start.id)
            .param("limit", limit)
            .query { rs, _ -> rs.toAsset() }
            .list()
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
