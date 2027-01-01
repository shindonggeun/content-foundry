package foundry.domainlayer.production.adapter.out.persistence

import foundry.domainlayer.production.application.port.out.SceneAssetStore
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.SceneAssetJob
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/**
 * 제작에 쓸 결과. 이 제작이 만든 것과 앞 제작에서 가져다 쓰는 것이다. 이전 앱으로 되돌린 동안 다시 쓰던 장면을 새로 만들었으면 둘 다
 * 있다. [made] 인 것이 뒤에 오게 정렬해 새로 만든 것을 쓴다.
 */
private const val RESULTS = """
    (SELECT a.scene_id, a.step, a.asset_id, true AS made FROM scene_assets a
     WHERE a.channel_id = :channelId AND a.production_id = :productionId
     UNION ALL
     SELECT a.scene_id, a.step, a.asset_id, false FROM scene_reuses r
     JOIN scene_assets a ON a.channel_id = r.channel_id AND a.scene_id = r.scene_id AND a.id = r.scene_asset_id
     WHERE r.channel_id = :channelId AND r.production_id = :productionId) results
"""

/** `scene_assets`, `scene_reuses`, `scene_regenerations` */
@Repository
class JdbcSceneAssetStore(private val jdbc: JdbcClient) : SceneAssetStore {
    override fun exists(production: Production, sceneId: UUID, step: SceneStep): Boolean = jdbc
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM scene_assets
                WHERE channel_id = :channelId AND production_id = :productionId AND scene_id = :sceneId AND step = :step
            )
            """,
        )
        .param("channelId", production.channelId)
        .param("productionId", production.id)
        .param("sceneId", sceneId)
        .param("step", step.name)
        .query(Boolean::class.java)
        .single()

    override fun findSteps(production: Production): Map<UUID, Set<SceneStep>> = jdbc
        .sql("SELECT scene_id, step FROM $RESULTS")
        .param("channelId", production.channelId)
        .param("productionId", production.id)
        .query { rs, _ -> rs.uuid("scene_id") to SceneStep.valueOf(rs.getString("step")) }
        .list().groupBy({ it.first }, { it.second }).mapValues { (_, steps) -> steps.toSet() }

    override fun findVideos(production: Production): Map<UUID, UUID> = jdbc
        .sql("SELECT scene_id, asset_id FROM $RESULTS WHERE step = :step ORDER BY made")
        .param("channelId", production.channelId)
        .param("productionId", production.id)
        .param("step", SceneStep.VIDEO.name)
        .query { rs, _ -> rs.uuid("scene_id") to rs.uuid("asset_id") }
        .list().toMap()

    override fun insert(production: Production, job: SceneAssetJob, width: Int, height: Int) {
        jdbc.sql(
            """
            INSERT INTO scene_assets (id, channel_id, production_id, scene_id, step, job_id, asset_id, width, height)
            VALUES (:id, :channelId, :productionId, :sceneId, :step, :jobId, :assetId, :width, :height)
            """,
        )
            .param("id", UUID.randomUUID())
            .param("channelId", production.channelId)
            .param("productionId", production.id)
            .param("sceneId", job.sceneId)
            .param("step", job.step.name)
            .param("jobId", job.id)
            .param("assetId", job.assetId)
            .param("width", width)
            .param("height", height)
            .update()
    }

    override fun insertReuses(production: Production, videos: Map<UUID, UUID>) {
        if (videos.isEmpty()) return
        val count = jdbc.sql(
            """
            INSERT INTO scene_reuses (production_id, scene_id, channel_id, scene_asset_id)
            SELECT :productionId, scene_id, channel_id, id FROM scene_assets
            WHERE channel_id = :channelId AND asset_id IN (:assetIds)
            """,
        )
            .param("productionId", production.id)
            .param("channelId", production.channelId)
            .param("assetIds", videos.values)
            .update()
        check(count == videos.size) { "앞 제작이 만든 영상이 아닌 것이 있습니다: ${production.id}" }
    }

    override fun isRegenerated(production: Production, sceneId: UUID): Boolean = jdbc
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM scene_regenerations
                WHERE channel_id = :channelId AND production_id = :productionId AND scene_id = :sceneId
            )
            """,
        )
        .param("channelId", production.channelId)
        .param("productionId", production.id)
        .param("sceneId", sceneId)
        .query(Boolean::class.java)
        .single()

    override fun findRegenerated(production: Production): Set<UUID> = jdbc
        .sql("SELECT scene_id FROM scene_regenerations WHERE channel_id = :channelId AND production_id = :productionId")
        .param("channelId", production.channelId)
        .param("productionId", production.id)
        .query { rs, _ -> rs.uuid("scene_id") }
        .set()

    override fun insertRegeneration(production: Production, job: SceneAssetJob) {
        jdbc.sql(
            """
            INSERT INTO scene_regenerations (production_id, scene_id, channel_id, job_id)
            VALUES (:productionId, :sceneId, :channelId, :jobId)
            """,
        )
            .param("productionId", production.id)
            .param("sceneId", job.sceneId)
            .param("channelId", production.channelId)
            .param("jobId", job.id)
            .update()
    }
}
