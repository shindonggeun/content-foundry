package foundry.domainlayer.search.adapter.out.persistence

import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.FoundLink
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.PageVersion
import foundry.domainlayer.search.domain.model.ReadRecord
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.SearchRecord
import foundry.domainlayer.search.domain.model.SearchResult
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.UnresponsiveEngine
import foundry.domainlayer.search.domain.model.WebActivity
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.error.kinds
import foundry.global.hash.sha256Hex
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.dao.DataIntegrityViolationException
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
    override fun addSearch(answerId: UUID, provider: SearchProvider, query: SearchQuery, outcome: SearchOutcome) = hidingValues {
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
    override fun addRead(answerId: UUID, provider: PageProvider, url: WebUrl, outcome: PageOutcome) = hidingValues {
        val channelId = channelOf(answerId)
        val page = (outcome as? PageOutcome.Read)?.page
        val versionId = page?.let { saveVersion(channelId, provider, url, it) }
        val failure = outcome as? PageOutcome.Failed
        // 트랜잭션을 시작한 시각을 적으면, 주소의 잠금을 기다리는 사이 커밋된 읽기나 근거 승인보다 앞설 수 있다.
        // 컬럼의 기본값도 같은 함수지만(V39) 순서가 이 시각에 달려 있어 여기서 적는다. 성공한 읽기는 saveVersion 이 주소를 잠근 뒤의 시각을 적어, 같은 주소의 시각이 저장하고 커밋한 순서를 따른다.
        // 본문을 가져온 순서는 아니다. ReadPages.findSeenSince 가 이 순서에 기댄다. 실패한 읽기는 잠그지 않는다
        jdbc.sql(
            """
            INSERT INTO web_page_reads
                (id, channel_id, message_id, provider, url, url_hash, outcome, reason, http_status, version_id, final_url,
                 title, published_at, created_at)
            VALUES (:id, :channelId, :answerId, :provider, :url, :urlHash, :outcome, :reason, :httpStatus, :versionId, :finalUrl,
                :title, :publishedAt, clock_timestamp())
            """,
        )
            .param("id", UUID.randomUUID())
            .param("channelId", channelId)
            .param("answerId", answerId)
            .param("provider", provider.name)
            .param("url", url.value)
            .param("urlHash", url.hash)
            .param("outcome", if (failure == null) "OK" else "FAILED")
            .param("reason", failure?.reason?.name)
            .param("httpStatus", failure?.httpStatus)
            .param("versionId", versionId)
            .param("finalUrl", page?.finalUrl?.value)
            .param("title", page?.title)
            .param("publishedAt", page?.publishedAt?.atOffset(ZoneOffset.UTC))
            .update()
    }

    /** PostgreSQL 은 거절한 행을 오류 문장에 적는다. 검색어, 주소, 본문이 로그에 남지 않게 원인을 붙이지 않는다. */
    private fun hidingValues(save: () -> Unit) = try {
        save()
    } catch (e: DataIntegrityViolationException) {
        throw IllegalStateException("검색이나 읽기의 기록을 저장하지 못했습니다(${e.kinds()})")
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
                    (id, channel_id, url, url_hash, version_no, content_hash, provider, media_type, body, truncated)
                SELECT :id, :channelId, :url, :urlHash, COALESCE(MAX(version_no), 0) + 1, :contentHash, :provider, :mediaType,
                    :body, :truncated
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
            .param("mediaType", page.mediaType)
            .param("body", page.text)
            .param("truncated", page.truncated)
            .query { rs, _ -> rs.uuid("id") }
            .single()
    }

    override fun wasFound(answerId: UUID, url: WebUrl, wholeConversation: Boolean): Boolean = jdbc
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM conversation_messages a
                JOIN conversation_messages m ON m.conversation_id = a.conversation_id
                JOIN web_searches s ON s.channel_id = m.channel_id AND s.message_id = m.id
                JOIN web_search_results r ON r.channel_id = s.channel_id AND r.search_id = s.id
                WHERE a.id = :answerId AND r.url_hash = :urlHash AND (:wholeConversation OR m.id = a.id))
            """,
        )
        .param("answerId", answerId)
        .param("wholeConversation", wholeConversation)
        .param("urlHash", url.hash)
        .query { rs, _ -> rs.getBoolean(1) }
        .single()

    override fun findByAnswer(conversationId: UUID, answerId: UUID): WebActivity? = jdbc
        .sql(
            """
            SELECT channel_id FROM conversation_messages
            WHERE id = :answerId AND conversation_id = :conversationId AND role = 'ASSISTANT'
            """,
        )
        .param("answerId", answerId)
        .param("conversationId", conversationId)
        .query { rs, _ -> rs.uuid("channel_id") }
        .optional().getOrNull()
        ?.let { WebActivity(findSearches(it, answerId), findReads(it, answerId)) }

    private fun findSearches(channelId: UUID, answerId: UUID): List<SearchRecord> {
        val links = mutableMapOf<UUID, MutableList<FoundLink>>()
        val searches = jdbc
            .sql(
                """
                SELECT id, provider, query, reason, http_status, unresponsive, created_at FROM web_searches
                WHERE channel_id = :channelId AND message_id = :answerId
                ORDER BY created_at, id
                """,
            )
            .param("channelId", channelId)
            .param("answerId", answerId)
            .query { rs, _ ->
                SearchRecord(
                    id = rs.uuid("id"),
                    provider = SearchProvider.valueOf(rs.getString("provider")),
                    query = rs.getString("query"),
                    reason = rs.failure(),
                    httpStatus = rs.httpStatus(),
                    unresponsive = json.readTree(rs.getString("unresponsive")).values()
                        .map { UnresponsiveEngine(it["engine"].asString(), it["message"].asString()) },
                    results = links.getOrPut(rs.uuid("id")) { mutableListOf() },
                    createdAt = rs.instant("created_at"),
                )
            }
            .list()
        // 검색보다 먼저 읽으면 그 사이에 저장된 검색이 0건으로 보인다
        jdbc
            .sql(
                """
                SELECT r.search_id, r.url, r.title FROM web_search_results r
                JOIN web_searches s ON s.channel_id = r.channel_id AND s.id = r.search_id
                WHERE s.channel_id = :channelId AND s.message_id = :answerId
                ORDER BY r.search_id, r.seq
                """,
            )
            .param("channelId", channelId)
            .param("answerId", answerId)
            .query { rs, _ -> links[rs.uuid("search_id")]?.add(FoundLink(rs.getString("url"), rs.getString("title"))) }
            .list()
        return searches
    }

    private fun findReads(channelId: UUID, answerId: UUID): List<ReadRecord> = jdbc
        .sql(
            """
            SELECT r.id, r.provider, r.url, r.reason, r.http_status, r.version_id, r.final_url, r.title, r.published_at,
                r.created_at, v.version_no, v.content_hash, v.provider AS version_provider, v.truncated, v.fetched_at
            FROM web_page_reads r
            LEFT JOIN web_page_versions v ON v.channel_id = r.channel_id AND v.id = r.version_id
            WHERE r.channel_id = :channelId AND r.message_id = :answerId
            ORDER BY r.created_at, r.id
            """,
        )
        .param("channelId", channelId)
        .param("answerId", answerId)
        .query { rs, _ ->
            ReadRecord(
                id = rs.uuid("id"),
                provider = PageProvider.valueOf(rs.getString("provider")),
                url = rs.getString("url"),
                reason = rs.failure(),
                httpStatus = rs.httpStatus(),
                version = if (rs.getObject("version_id") == null) null else rs.toVersion(),
                finalUrl = rs.getString("final_url"),
                title = rs.getString("title"),
                publishedAt = rs.instantOrNull("published_at"),
                createdAt = rs.instant("created_at"),
            )
        }
        .list()

    private fun ResultSet.toVersion() = PageVersion(
        id = uuid("version_id"),
        versionNo = getInt("version_no"),
        contentHash = getString("content_hash"),
        provider = PageProvider.valueOf(getString("version_provider")),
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
