package foundry.adapter.persistence

import foundry.application.search.FoundLink
import foundry.application.search.PageOutcome
import foundry.application.search.PageProvider
import foundry.application.search.PageVersion
import foundry.application.search.ReadRecord
import foundry.application.search.SearchLog
import foundry.application.search.SearchOutcome
import foundry.application.search.SearchProvider
import foundry.application.search.SearchQuery
import foundry.application.search.SearchRecord
import foundry.application.search.SearchResult
import foundry.application.search.ToolFailure
import foundry.application.search.UnresponsiveEngine
import foundry.application.search.WebActivity
import foundry.application.search.WebPage
import foundry.application.search.WebUrl
import foundry.application.sha256Hex
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `web_searches`, `web_search_results`, `web_page_versions`, `web_page_reads` */
@Repository
class JdbcSearchLog(private val jdbc: JdbcClient, private val json: JsonMapper) : SearchLog {
    @Transactional
    override fun addSearch(answerId: UUID, provider: SearchProvider, query: SearchQuery, outcome: SearchOutcome) {
        val channelId = channelOf(answerId)
        val searchId = UUID.randomUUID()
        val results = (outcome as? SearchOutcome.Found)?.results.orEmpty()
        val failure = outcome as? SearchOutcome.Failed
        val unresponsive = outcome.unresponsive.map { mapOf("engine" to it.engine, "message" to it.message) }
        jdbc.sql(
            """
            INSERT INTO web_searches
                (id, channel_id, message_id, provider, query, outcome, reason, http_status, result_count, unresponsive)
            VALUES (:id, :channelId, :answerId, :provider, :query, :outcome, :reason, :httpStatus, :resultCount,
                CAST(:unresponsive AS jsonb))
            """,
        )
            .param("id", searchId)
            .param("channelId", channelId)
            .param("answerId", answerId)
            .param("provider", provider.name)
            .param("query", query.value)
            .param("outcome", if (failure == null) "OK" else "FAILED")
            .param("reason", failure?.reason?.name)
            .param("httpStatus", failure?.httpStatus)
            .param("resultCount", results.size)
            .param("unresponsive", json.writeValueAsString(unresponsive))
            .update()
        if (results.isNotEmpty()) insertResults(channelId, searchId, results)
    }

    private fun insertResults(channelId: UUID, searchId: UUID, results: List<SearchResult>) {
        val rows = results.joinToString { "(?, ?, ?, ?, ?, ?, ?, ?)" }
        val values = results.flatMapIndexed { index, result ->
            listOf(
                searchId, channelId, index + 1, result.url.value, result.url.hash, result.title, result.snippet, result.engine,
            )
        }
        jdbc.sql("INSERT INTO web_search_results (search_id, channel_id, seq, url, url_hash, title, snippet, engine) VALUES $rows")
            .params(values).update()
    }

    @Transactional
    override fun addRead(answerId: UUID, provider: PageProvider, url: WebUrl, outcome: PageOutcome) {
        val channelId = channelOf(answerId)
        val versionId = (outcome as? PageOutcome.Read)?.let { saveVersion(channelId, provider, url, it.page) }
        val failure = outcome as? PageOutcome.Failed
        jdbc.sql(
            """
            INSERT INTO web_page_reads (id, channel_id, message_id, url, url_hash, outcome, reason, http_status, version_id)
            VALUES (:id, :channelId, :answerId, :url, :urlHash, :outcome, :reason, :httpStatus, :versionId)
            """,
        )
            .param("id", UUID.randomUUID())
            .param("channelId", channelId)
            .param("answerId", answerId)
            .param("url", url.value)
            .param("urlHash", url.hash)
            .param("outcome", if (failure == null) "OK" else "FAILED")
            .param("reason", failure?.reason?.name)
            .param("httpStatus", failure?.httpStatus)
            .param("versionId", versionId)
            .update()
    }

    private fun saveVersion(channelId: UUID, provider: PageProvider, url: WebUrl, page: WebPage): UUID {
        // 버전이 아직 없으면 잠글 행이 없다. 같은 주소를 동시에 읽은 답변들이 같은 번호를 매기지 않게 한다
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
            .param("key", "web_page_versions:$channelId:${url.hash}")
            .query { _, _ -> }
            .single()
        val contentHash = sha256Hex(page.text.toByteArray())
        val same = jdbc
            .sql(
                """
                SELECT id FROM web_page_versions
                WHERE channel_id = :channelId AND url_hash = :urlHash AND content_hash = :contentHash
                """,
            )
            .param("channelId", channelId)
            .param("urlHash", url.hash)
            .param("contentHash", contentHash)
            .query { rs, _ -> rs.uuid("id") }
            .optional().getOrNull()
        if (same != null) return same
        return jdbc
            .sql(
                """
                INSERT INTO web_page_versions
                    (id, channel_id, url, url_hash, version_no, content_hash, provider, final_url, media_type, title,
                     published_at, body, truncated)
                SELECT :id, :channelId, :url, :urlHash, COALESCE(MAX(version_no), 0) + 1, :contentHash, :provider, :finalUrl,
                    :mediaType, CAST(:title AS varchar), CAST(:publishedAt AS timestamptz), :body, :truncated
                FROM web_page_versions WHERE channel_id = :channelId AND url_hash = :urlHash
                RETURNING id
                """,
            )
            .param("id", UUID.randomUUID())
            .param("channelId", channelId)
            .param("url", url.value)
            .param("urlHash", url.hash)
            .param("contentHash", contentHash)
            .param("provider", provider.name)
            .param("finalUrl", page.finalUrl.value)
            .param("mediaType", page.mediaType)
            .param("title", page.title)
            .param("publishedAt", page.publishedAt?.atOffset(ZoneOffset.UTC))
            .param("body", page.text)
            .param("truncated", page.truncated)
            .query { rs, _ -> rs.uuid("id") }
            .single()
    }

    override fun wasFound(answerId: UUID, url: WebUrl): Boolean = jdbc
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM conversation_messages a
                JOIN conversation_messages m ON m.conversation_id = a.conversation_id
                JOIN web_searches s ON s.channel_id = m.channel_id AND s.message_id = m.id
                JOIN web_search_results r ON r.channel_id = s.channel_id AND r.search_id = s.id
                WHERE a.id = :answerId AND r.url_hash = :urlHash)
            """,
        )
        .param("answerId", answerId)
        .param("urlHash", url.hash)
        .query { rs, _ -> rs.getBoolean(1) }
        .single()

    override fun findByAnswer(conversationId: UUID, answerId: UUID) =
        WebActivity(findSearches(conversationId, answerId), findReads(conversationId, answerId))

    private fun findSearches(conversationId: UUID, answerId: UUID): List<SearchRecord> {
        val links = jdbc
            .sql(
                """
                SELECT r.search_id, r.url, r.title FROM web_search_results r
                JOIN web_searches s ON s.channel_id = r.channel_id AND s.id = r.search_id
                JOIN conversation_messages m ON m.channel_id = s.channel_id AND m.id = s.message_id
                WHERE m.id = :answerId
                ORDER BY r.search_id, r.seq
                """,
            )
            .param("answerId", answerId)
            .query { rs, _ -> rs.uuid("search_id") to FoundLink(rs.getString("url"), rs.getString("title")) }
            .list()
            .groupBy({ it.first }, { it.second })
        return jdbc
            .sql(
                """
                SELECT s.id, s.provider, s.query, s.reason, s.http_status, s.unresponsive, s.created_at FROM web_searches s
                JOIN conversation_messages m ON m.channel_id = s.channel_id AND m.id = s.message_id
                WHERE m.id = :answerId AND m.conversation_id = :conversationId
                ORDER BY s.created_at, s.id
                """,
            )
            .param("answerId", answerId)
            .param("conversationId", conversationId)
            .query { rs, _ ->
                SearchRecord(
                    id = rs.uuid("id"),
                    provider = SearchProvider.valueOf(rs.getString("provider")),
                    query = rs.getString("query"),
                    reason = rs.failure(),
                    httpStatus = rs.httpStatus(),
                    unresponsive = json.readTree(rs.getString("unresponsive")).values()
                        .map { UnresponsiveEngine(it["engine"].asString(), it["message"].asString()) },
                    results = links[rs.uuid("id")].orEmpty(),
                    createdAt = rs.instant("created_at"),
                )
            }
            .list()
    }

    private fun findReads(conversationId: UUID, answerId: UUID): List<ReadRecord> = jdbc
        .sql(
            """
            SELECT r.id, r.url, r.reason, r.http_status, r.created_at, v.id AS version_id, v.version_no, v.content_hash,
                v.provider, v.final_url, v.title, v.published_at, v.truncated, v.fetched_at
            FROM web_page_reads r
            JOIN conversation_messages m ON m.channel_id = r.channel_id AND m.id = r.message_id
            LEFT JOIN web_page_versions v ON v.channel_id = r.channel_id AND v.id = r.version_id
            WHERE m.id = :answerId AND m.conversation_id = :conversationId
            ORDER BY r.created_at, r.id
            """,
        )
        .param("answerId", answerId)
        .param("conversationId", conversationId)
        .query { rs, _ ->
            ReadRecord(
                id = rs.uuid("id"),
                url = rs.getString("url"),
                reason = rs.failure(),
                httpStatus = rs.httpStatus(),
                version = if (rs.getObject("version_id") == null) null else rs.toVersion(),
                createdAt = rs.instant("created_at"),
            )
        }
        .list()

    private fun ResultSet.toVersion() = PageVersion(
        id = uuid("version_id"),
        versionNo = getInt("version_no"),
        contentHash = getString("content_hash"),
        provider = PageProvider.valueOf(getString("provider")),
        finalUrl = getString("final_url"),
        title = getString("title"),
        publishedAt = instantOrNull("published_at"),
        truncated = getBoolean("truncated"),
        fetchedAt = instant("fetched_at"),
    )

    private fun ResultSet.failure() = getString("reason")?.let(ToolFailure::valueOf)

    private fun ResultSet.httpStatus() = getInt("http_status").takeUnless { wasNull() }

    private fun channelOf(answerId: UUID): UUID = jdbc
        .sql("SELECT channel_id FROM conversation_messages WHERE id = :answerId AND role = 'ASSISTANT'")
        .param("answerId", answerId)
        .query { rs, _ -> rs.uuid("channel_id") }
        .single()
}
