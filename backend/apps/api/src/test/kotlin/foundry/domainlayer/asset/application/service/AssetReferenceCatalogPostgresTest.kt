package foundry.domainlayer.asset.application.service

import foundry.support.PostgresApiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * 파일을 가리키는 표를 더하면 실패한다. 삭제는 되돌릴 수 없으므로 새 표도 사용처로 읽고, 쓰는 중인 파일을 지우지 못하게 한다.
 *
 * 고치는 순서: `JdbcAssetReferenceReader` 의 조회와 `AssetReferenceKind` 에 새 사용처를 더하고, 그 사용처가 보이는지
 * `AssetRetentionPostgresTest` 에서 확인한 뒤 아래 목록에 적는다.
 */
@PostgresApiTest
class AssetReferenceCatalogPostgresTest @Autowired constructor(private val jdbc: JdbcClient) {
    /** `JdbcAssetReferenceReader` 가 읽는 외래 키. */
    private val covered = setOf(
        "scene_videos.asset_id",
        "audio_tracks.asset_id",
        "audio_track_rights.evidence_asset_id",
        "narration_lines.asset_id",
        "claim_evidence_assets.asset_id",
        "renders.asset_id",
        "scene_assets.asset_id",
    )

    /** 외래 키가 없어 파일을 붙잡지 않는 열과 그 이유. */
    private val notHolding = mapOf(
        "scene_videos.audio_asset_id" to "asset_id 와 같을 때만 뜻이 있다(V36). 다르면 옛 파일의 기록이다",
        "scene_videos.voice_checked_asset_id" to "audio_asset_id 와 같다(V36)",
        "asset_deletions.asset_id" to "이미 삭제한 파일의 정리 기록이다(V38)",
        "scene_reuses.scene_asset_id" to "파일이 아니라 scene_assets 의 행이다(V47). 그 행의 asset_id 가 파일을 붙잡고, 행은 지울 수 없다",
    )

    @Test
    fun `every foreign key to a file is read as a use and refuses deletion`() {
        val keys = jdbc.sql(
            """
            SELECT c.conrelid::regclass || '.' || a.attname, c.confdeltype = 'a' AND NOT c.condeferrable
            FROM pg_constraint c
            CROSS JOIN LATERAL unnest(c.conkey, c.confkey) AS k(source, target)
            JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.source
            JOIN pg_attribute t ON t.attrelid = c.confrelid AND t.attnum = k.target
            WHERE c.contype = 'f' AND c.confrelid = 'assets'::regclass AND t.attname <> 'channel_id'
            """,
        ).query { rs, _ -> rs.getString(1) to rs.getBoolean(2) }.list()
        assertEquals(covered, keys.map { it.first }.toSet()) { "사용처로 읽지 않는 외래 키가 있거나 목록이 낡았습니다" }
        assertEquals(emptyList<String>(), keys.filterNot { it.second }.map { it.first }) {
            "파일을 지울 때 바로 거절하지 않는 외래 키입니다. CASCADE, SET NULL, DEFERRABLE 을 쓰지 않습니다"
        }
    }

    /** 이름으로 찾는다. 파일을 가리키는 열의 이름은 `asset_id` 나 `asset_ids` 로 끝낸다. */
    @Test
    fun `columns naming a file without a foreign key are explained`() {
        val columns = jdbc.sql(
            """
            SELECT c.oid::regclass || '.' || a.attname
            FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
            WHERE c.relkind IN ('r', 'p') AND c.relnamespace = 'public'::regnamespace
              AND a.attnum > 0 AND NOT a.attisdropped AND a.attname ~ 'asset_ids?$'
            """,
        ).query(String::class.java).list().filterNotNull().toSet()
        assertEquals(notHolding.keys, columns - covered) { "외래 키를 걸거나, 파일을 붙잡지 않는 이유를 적습니다" }
    }
}
