package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.discovery.application.port.out.SourceOriginStore
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `claim_source_origins`. 같은 주소의 다른 버전은 `web_page_versions` 에서 찾는다. */
@Repository
class JdbcSourceOriginStore(private val jdbc: JdbcClient) : SourceOriginStore {
    // 원천이 아직 없으면 잠글 행이 없다. 같은 주소의 다른 버전에 다른 원천이 붙는 것도 막아야 해서 채널로 잠근다
    override fun lock(channelId: UUID) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
            .param("key", "claim_source_origins:$channelId")
            .query { _, _ -> }
            .single()
    }

    override fun find(channelId: UUID, versionIds: Set<UUID>): Map<UUID, UUID> {
        if (versionIds.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT v.id, origin.origin_id
                FROM web_page_versions v
                CROSS JOIN LATERAL (
                    SELECT o.origin_id
                    FROM web_page_versions same
                    JOIN claim_source_origins o ON o.channel_id = same.channel_id AND o.source_version_id = same.id
                    WHERE same.channel_id = v.channel_id AND same.url_hash = v.url_hash
                    ORDER BY same.id = v.id DESC, same.version_no DESC
                    LIMIT 1) origin
                WHERE v.channel_id = :channelId AND v.id IN (:versionIds)
                """,
            )
            .param("channelId", channelId)
            .param("versionIds", versionIds)
            .query { rs, _ -> rs.uuid("id") to rs.uuid("origin_id") }
            .list().toMap()
    }

    override fun add(channelId: UUID, origins: Map<UUID, UUID>) {
        if (origins.isEmpty()) return
        val rows = origins.keys.joinToString { "(?, ?, ?)" }
        jdbc.sql(
            """
            INSERT INTO claim_source_origins (channel_id, source_version_id, origin_id) VALUES $rows
            ON CONFLICT (channel_id, source_version_id) DO NOTHING
            """,
        ).params(origins.flatMap { (version, origin) -> listOf(channelId, version, origin) }).update()
    }
}
