package foundry.domainlayer.render.adapter.out.persistence

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.render.application.port.out.RenderStore
import foundry.domainlayer.render.domain.model.MusicUse
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `renders` */
@Repository
class JdbcRenderStore(private val jdbc: JdbcClient) : RenderStore {
    override fun exists(production: Production): Boolean = jdbc
        .sql("SELECT EXISTS (SELECT 1 FROM renders WHERE channel_id = :channelId AND production_id = :productionId)")
        .param("channelId", production.channelId)
        .param("productionId", production.id)
        .query(Boolean::class.java)
        .single()

    override fun insert(
        production: Production, jobId: UUID, assetId: UUID, timelineSha256: String, recordJson: String, music: MusicUse,
    ) {
        jdbc.sql(
            """
            INSERT INTO renders (id, channel_id, production_id, job_id, asset_id, timeline_sha256, check_record)
            VALUES (:id, :channelId, :productionId, :jobId, :assetId, :timelineSha256,
                    :record::jsonb || jsonb_build_object('music', CAST(:music AS text)))
            """,
        )
            .param("id", UUID.randomUUID())
            .param("channelId", production.channelId)
            .param("productionId", production.id)
            .param("jobId", jobId)
            .param("assetId", assetId)
            .param("timelineSha256", timelineSha256)
            .param("record", recordJson)
            .param("music", music.name)
            .update()
    }
}
