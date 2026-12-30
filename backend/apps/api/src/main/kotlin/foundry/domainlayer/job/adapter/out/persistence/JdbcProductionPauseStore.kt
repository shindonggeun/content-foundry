package foundry.domainlayer.job.adapter.out.persistence

import foundry.domainlayer.job.application.port.out.PauseTransition
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.port.out.kind
import foundry.domainlayer.job.domain.model.ProductionPause
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
class JdbcProductionPauseStore(private val jdbc: JdbcClient) : ProductionPauseStore {
    override fun active(): Set<ProductionPause> = jdbc.sql(
        "SELECT scope, channel_id, provider FROM production_pause_state WHERE paused",
    ).query { rs, _ ->
        when (val kind = rs.getString("scope")) {
            "GLOBAL" -> ProductionPause.Global
            "CHANNEL" -> ProductionPause.Channel(rs.getObject("channel_id", UUID::class.java))
            "PROVIDER" -> ProductionPause.Provider(rs.getString("provider"))
            "PUBLICATION" -> ProductionPause.Publication
            else -> error("알 수 없는 정지 범위: $kind")
        }
    }.list().toSet()

    override fun holdChannel(channelId: UUID): Boolean = jdbc
        .sql("SELECT id FROM channels WHERE id = :channelId FOR KEY SHARE")
        .param("channelId", channelId)
        .query(UUID::class.java)
        .optional().isPresent

    override fun change(scope: ProductionPause, paused: Boolean): PauseTransition? {
        // 최초 재개도 비활성 행을 만든다. 이후에는 같은 행을 잠근 뒤 최신 상태와 비교한다.
        return jdbc.sql(
            """
            INSERT INTO production_pause_state AS current_state (id, scope, channel_id, provider, paused, revision)
            VALUES (:id, :scope, :channel, :provider, :paused, CASE WHEN :paused THEN 1 ELSE 0 END)
            ON CONFLICT (scope, channel_id, provider) DO UPDATE
                SET paused = EXCLUDED.paused, revision = current_state.revision + 1
                WHERE current_state.paused <> EXCLUDED.paused
            RETURNING id, revision
            """,
        )
            .param("id", UUID.randomUUID())
            .param("scope", scope.kind)
            .param("channel", (scope as? ProductionPause.Channel)?.id)
            .param("provider", (scope as? ProductionPause.Provider)?.code)
            .param("paused", paused)
            .query { rs, _ -> PauseTransition(rs.getObject("id", UUID::class.java), rs.getLong("revision")) }
            .optional().orElse(null)?.takeIf { it.revision > 0 }
    }
}
