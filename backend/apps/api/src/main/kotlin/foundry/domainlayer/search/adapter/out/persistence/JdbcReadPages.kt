package foundry.domainlayer.search.adapter.out.persistence

import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** 주소마다 두 조회 모두 `web_page_reads_latest_idx` 를 쓴다. */
internal const val FIND_SEEN_SINCE_SQL =
    """
    SELECT DISTINCT page.url_hash, seen.version_id
    FROM unnest(CAST(:hashes AS text[])) AS page (url_hash)
    CROSS JOIN LATERAL (
        (SELECT version_id FROM web_page_reads
         WHERE channel_id = :channelId AND url_hash = page.url_hash AND outcome = 'OK' AND created_at <= :since
         ORDER BY created_at DESC, id DESC
         LIMIT 1)
        UNION ALL
        SELECT version_id FROM web_page_reads
        WHERE channel_id = :channelId AND url_hash = page.url_hash AND outcome = 'OK' AND created_at > :since) AS seen
    """

/** `web_page_reads`, `web_page_versions` */
@Repository
class JdbcReadPages(private val jdbc: JdbcClient) : ReadPages {
    override fun findLatest(conversationId: UUID, seqs: IntRange, urls: Set<WebUrl>): Map<WebUrl, UUID> {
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
                    WHERE m.conversation_id = :conversationId AND m.seq BETWEEN :firstSeq AND :lastSeq
                        AND r.outcome = 'OK' AND r.url_hash IN (:hashes)
                    ORDER BY r.url_hash, r.created_at DESC, r.id DESC) latest
                JOIN web_page_versions v ON v.channel_id = latest.channel_id AND v.id = latest.version_id
                WHERE v.provider = 'HTTP'
                """,
            )
            .param("conversationId", conversationId)
            .param("firstSeq", seqs.first)
            .param("lastSeq", seqs.last)
            .param("hashes", byHash.keys)
            .query { rs, _ -> byHash.getValue(rs.getString("url_hash")) to rs.uuid("version_id") }
            .list().toMap()
    }

    override fun findCurrent(channelId: UUID, urls: Set<WebUrl>): Map<WebUrl, UUID> {
        if (urls.isEmpty()) return emptyMap()
        val byHash = urls.associateBy { it.hash }
        val versions = jdbc
            .sql("SELECT url_hash, id FROM web_page_versions WHERE channel_id = :channelId AND url_hash IN (:hashes)")
            .param("channelId", channelId)
            .param("hashes", byHash.keys)
            .query { rs, _ -> rs.getString("url_hash") to rs.uuid("id") }
            .list().groupBy({ it.first }, { it.second })
        // 본문이 바뀐 적이 없으면 하나뿐인 버전이 최근이다. 바뀐 주소만 읽기 기록에서 찾는다
        val (changed, unchanged) = versions.entries.partition { it.value.size > 1 }
        return unchanged.associate { (hash, ids) -> byHash.getValue(hash) to ids.single() } +
            findLastRead(channelId, changed.map { it.key }).mapKeys { byHash.getValue(it.key) }
    }

    /** `web_page_reads_latest_idx` 와 조건, 순서를 맞춘다. */
    private fun findLastRead(channelId: UUID, hashes: List<String>): Map<String, UUID> {
        if (hashes.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT DISTINCT ON (url_hash) url_hash, version_id
                FROM web_page_reads
                WHERE channel_id = :channelId AND outcome = 'OK' AND url_hash IN (:hashes)
                ORDER BY url_hash, created_at DESC, id DESC
                """,
            )
            .param("channelId", channelId)
            .param("hashes", hashes)
            .query { rs, _ -> rs.getString("url_hash") to rs.uuid("version_id") }
            .list().toMap()
    }

    override fun findSeenSince(channelId: UUID, urls: Set<WebUrl>, since: Instant): Map<WebUrl, Set<UUID>> {
        if (urls.isEmpty()) return emptyMap()
        val byHash = urls.associateBy { it.hash }
        return jdbc.sql(FIND_SEEN_SINCE_SQL)
            .param("channelId", channelId)
            .param("hashes", byHash.keys.toTypedArray())
            .param("since", since.atOffset(ZoneOffset.UTC))
            .query { rs, _ -> byHash.getValue(rs.getString("url_hash")) to rs.uuid("version_id") }
            .list().groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
    }

    override fun body(channelId: UUID, versionId: UUID): String = jdbc
        .sql("SELECT body FROM web_page_versions WHERE channel_id = :channelId AND id = :versionId")
        .param("channelId", channelId)
        .param("versionId", versionId)
        .query { rs, _ -> rs.getString("body") }
        .single()
}
