package foundry.domainlayer.search.adapter.out.persistence

import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `web_page_reads`, `web_page_versions` */
@Repository
class JdbcReadPages(private val jdbc: JdbcClient) : ReadPages {
    override fun findLatest(conversationId: UUID, upToSeq: Int, urls: Set<WebUrl>): Map<WebUrl, UUID> {
        if (urls.isEmpty()) return emptyMap()
        // 본문이 같으면 공급사가 달라도 있던 버전을 다시 쓴다. 그래서 읽기 기록이 아니라 버전의 provider 를 본다
        val byHash = urls.associateBy { it.hash }
        return jdbc
            .sql(
                """
                SELECT latest.url_hash, latest.version_id
                FROM (
                    SELECT DISTINCT ON (r.url_hash) r.channel_id, r.url_hash, r.version_id
                    FROM conversation_messages m
                    JOIN web_page_reads r ON r.channel_id = m.channel_id AND r.message_id = m.id
                    WHERE m.conversation_id = :conversationId AND m.seq <= :upToSeq
                        AND r.outcome = 'OK' AND r.url_hash IN (:hashes)
                    ORDER BY r.url_hash, r.created_at DESC, r.id DESC) latest
                JOIN web_page_versions v ON v.channel_id = latest.channel_id AND v.id = latest.version_id
                WHERE v.provider = 'HTTP'
                """,
            )
            .param("conversationId", conversationId)
            .param("upToSeq", upToSeq)
            .param("hashes", byHash.keys)
            .query { rs, _ -> byHash.getValue(rs.getString("url_hash")) to rs.uuid("version_id") }
            .list().toMap()
    }

    override fun body(channelId: UUID, versionId: UUID): String = jdbc
        .sql("SELECT body FROM web_page_versions WHERE channel_id = :channelId AND id = :versionId")
        .param("channelId", channelId)
        .param("versionId", versionId)
        .query { rs, _ -> rs.getString("body") }
        .single()
}
