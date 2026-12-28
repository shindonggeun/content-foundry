package foundry

import foundry.application.auth.PasswordHasher
import foundry.application.search.PageOutcome
import foundry.application.search.PageProvider
import foundry.application.search.SearchLog
import foundry.application.search.SearchOutcome
import foundry.application.search.SearchProvider
import foundry.application.search.SearchQuery
import foundry.application.search.SearchResult
import foundry.application.search.ToolFailure
import foundry.application.search.UnresponsiveEngine
import foundry.application.search.WebPage
import foundry.application.search.WebUrl
import foundry.application.sha256Hex
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.addUser
import foundry.support.concurrently
import foundry.support.count
import foundry.support.newChannel
import foundry.support.newConversation
import foundry.support.readEvents
import foundry.support.sendMessage
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.util.UUID

/** P2-10 과 V16: 검색 결과와 읽어 저장한 원문이 갈리고, 기록은 고칠 수 없다. */
@PostgresApiTest
class SearchPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val log: SearchLog,
) {
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var conversation: UUID
    private lateinit var answer: UUID

    private val query = SearchQuery.parse("해저 케이블")!!
    private val url = WebUrl.parse("https://a.example.test/글")!!

    @BeforeEach
    fun openConversation() {
        session = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, session)
        conversation = newConversation(port, session, channel)
        answer = newAnswer()
    }

    @Test
    fun `searching alone stores no source`() {
        val other = WebUrl.parse("https://b.example.test/")!!
        log.addSearch(
            answer, SearchProvider.SEARXNG, query,
            SearchOutcome.Found(
                listOf(SearchResult(url, "제목", "요약", "brave"), SearchResult(other, "", "", null)),
                listOf(UnresponsiveEngine("google", "access denied")),
            ),
        )
        val activity = log.findByAnswer(conversation, answer)
        val search = activity.searches.single()
        assertEquals(listOf(SearchProvider.SEARXNG, "해저 케이블", null, null), search.run { listOf(provider, query, reason, httpStatus) })
        assertEquals(listOf(url.value to "제목", other.value to ""), search.results.map { it.url to it.title })
        assertEquals(listOf("google" to "access denied"), search.unresponsive.map { it.engine to it.message })
        assertEquals(0, activity.reads.size)
        assertEquals(0, count("web_page_versions"))
        assertEquals(1, jdbc.count("web_searches WHERE channel_id = ? AND result_count = 2", channel))
    }

    @Test
    fun `results are known to the whole conversation only`() {
        log.addSearch(answer, SearchProvider.FAKE, query, SearchOutcome.Found(listOf(SearchResult(url, "제목", "", null))))
        val next = newAnswer()
        assertTrue(log.wasFound(answer, url))
        assertTrue(log.wasFound(next, WebUrl.parse("https://A.example.test/글#x")!!))
        assertFalse(log.wasFound(answer, WebUrl.parse("https://a.example.test/")!!))
        val elsewhere = newAnswer(newConversation(port, session, channel))
        assertFalse(log.wasFound(elsewhere, url), "같은 채널의 다른 대화")
        assertFalse(log.wasFound(UUID.randomUUID(), url))
    }

    @Test
    fun `read text is stored by content`() {
        val published = Instant.parse("2026-12-01T00:00:00Z")
        val moved = WebUrl.parse("https://c.example.test/")!!
        read("본문 가", moved, "제목", published)
        read("본문 가")
        read("본문 나", truncated = true)
        read("본문 가")

        val versions = log.findByAnswer(conversation, answer).reads.map { checkNotNull(it.version) }
        assertEquals(listOf(1, 1, 2, 1), versions.map { it.versionNo })
        assertEquals(sha256Hex("본문 가".toByteArray()), versions.first().contentHash)
        assertEquals(sha256Hex("본문 나".toByteArray()), versions[2].contentHash)
        assertEquals(
            listOf(PageProvider.HTTP, moved.value, "제목", published, false),
            versions.first().run { listOf(provider, finalUrl, title, publishedAt, truncated) },
        )
        assertEquals(listOf(null, null, true), versions[2].run { listOf(title, publishedAt, truncated) })
        assertEquals(versions[0].id, versions[3].id)
        assertEquals(2, count("web_page_versions"))
        val body = jdbc.sql("SELECT body FROM web_page_versions WHERE id = ?").param(versions[0].id)
        assertEquals("본문 가", body.query(String::class.java).single())

        // 버전은 채널마다 따로 센다
        val otherChannel = newChannel(port, session)
        val otherConversation = newConversation(port, session, otherChannel)
        val otherAnswer = newAnswer(otherConversation)
        read("본문 나", answerId = otherAnswer)
        assertEquals(1, log.findByAnswer(otherConversation, otherAnswer).reads.single().version?.versionNo)
    }

    @Test
    fun `same page read at once is one version`() {
        concurrently(4) { read(if (it % 2 == 0) "짝" else "홀") }
        val versions = log.findByAnswer(conversation, answer).reads.map { checkNotNull(it.version) }
        assertEquals(4, versions.size)
        assertEquals(setOf(1, 2), versions.map { it.versionNo }.toSet())
        assertEquals(2, count("web_page_versions"))
    }

    @Test
    fun `failures keep their reason and nothing else`() {
        val engines = listOf(UnresponsiveEngine("google", "CAPTCHA"))
        log.addSearch(answer, SearchProvider.SEARXNG, query, SearchOutcome.Failed(ToolFailure.SEARCH_REJECTED, 403))
        log.addSearch(answer, SearchProvider.SEARXNG, query, SearchOutcome.Failed(ToolFailure.ENGINES_FAILED, unresponsive = engines))
        log.addRead(answer, PageProvider.HTTP, url, PageOutcome.Failed(ToolFailure.HTTP_STATUS, 999))
        log.addRead(answer, PageProvider.HTTP, url, PageOutcome.Failed(ToolFailure.BLOCKED_ADDRESS))
        val activity = log.findByAnswer(conversation, answer)
        assertEquals(
            listOf(ToolFailure.SEARCH_REJECTED to 403, ToolFailure.ENGINES_FAILED to null),
            activity.searches.map { it.reason to it.httpStatus },
        )
        assertEquals("CAPTCHA", activity.searches[1].unresponsive.single().message)
        assertEquals(
            listOf(ToolFailure.HTTP_STATUS to 999, ToolFailure.BLOCKED_ADDRESS to null),
            activity.reads.map { it.reason to it.httpStatus },
        )
        activity.reads.forEach { assertNull(it.version) }
        assertEquals(0, count("web_page_versions"))
    }

    @Test
    fun `record needs an answer and is read only through its conversation`() {
        val question = jdbc.sql("SELECT id FROM conversation_messages WHERE conversation_id = ? AND role = 'USER'")
            .param(conversation).query(UUID::class.java).single()
        listOf(UUID.randomUUID(), question).forEach { id ->
            assertThrows(RuntimeException::class.java) {
                log.addSearch(id, SearchProvider.FAKE, query, SearchOutcome.Found(emptyList()))
            }
            assertThrows(RuntimeException::class.java) { read("본문", answerId = id) }
        }
        assertEquals(listOf(0, 0, 0), listOf("web_searches", "web_page_reads", "web_page_versions").map(::count))

        log.addSearch(answer, SearchProvider.FAKE, query, SearchOutcome.Found(emptyList()))
        read("본문")
        val other = log.findByAnswer(newConversation(port, session, channel), answer)
        assertEquals(0, other.searches.size + other.reads.size)
    }

    @Test
    fun `body is not kept when the read cannot be recorded`() {
        jdbc.whileFailing("INSERT", "web_page_reads", "NEW.channel_id = '$channel'") {
            assertThrows(RuntimeException::class.java) { read("본문") }
        }
        jdbc.whileFailing("INSERT", "web_search_results", "NEW.channel_id = '$channel'") {
            assertThrows(RuntimeException::class.java) {
                log.addSearch(answer, SearchProvider.FAKE, query, SearchOutcome.Found(listOf(SearchResult(url, "", "", null))))
            }
        }
        assertEquals(listOf(0, 0, 0), listOf("web_searches", "web_page_reads", "web_page_versions").map(::count))
    }

    @Test
    fun `records cannot be changed or removed`() {
        log.addSearch(answer, SearchProvider.FAKE, query, SearchOutcome.Found(listOf(SearchResult(url, "제목", "", null))))
        read("본문")
        mapOf(
            "web_searches" to "query = '다른 검색어'", "web_search_results" to "title = '다른 제목'",
            "web_page_versions" to "body = '다른 본문'", "web_page_reads" to "created_at = now()",
        ).forEach { (table, change) ->
            val fixed = "append-only table: $table"
            rejected(fixed, "UPDATE $table SET $change WHERE channel_id = '$channel'")
            rejected(fixed, "DELETE FROM $table WHERE channel_id = '$channel'")
            rejected(fixed, "TRUNCATE $table CASCADE")
        }
    }

    /** 앱을 거치지 않아도 DB 가 잘못된 행을 거절한다. */
    @Test
    fun `rules are enforced by the database`() {
        log.addSearch(answer, SearchProvider.FAKE, query, SearchOutcome.Found(listOf(SearchResult(url, "제목", "", null))))
        read("본문")
        val other = newChannel(port, session)
        // 저장된 행을 바꿔 다시 넣는다. id 를 새로 매겨 PK 에는 걸리지 않는다
        fun copy(constraint: String, table: String, vararg changes: String) {
            val changed = (changes.toList() + "id = gen_random_uuid()").associate { it.substringBefore(" = ") to it.substringAfter(" = ") }
            val columns = jdbc
                .sql("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = ?")
                .param(table).query(String::class.java).list().filterNotNull()
            val values = columns.joinToString { changed[it] ?: it }
            rejected(constraint, "INSERT INTO $table (${columns.joinToString()}) SELECT $values FROM $table WHERE channel_id = '$channel'")
        }
        copy("web_searches_message_fk", "web_searches", "channel_id = '$other'")
        copy("web_searches_provider", "web_searches", "provider = 'GOOGLE'")
        copy("web_searches_query_not_blank", "web_searches", "query = ' '")
        copy("web_searches_outcome", "web_searches", "outcome = 'FAILED'", "result_count = 0")
        copy("web_searches_outcome", "web_searches", "reason = 'TIMEOUT'")
        copy("web_searches_outcome", "web_searches", "outcome = 'FAILED'", "result_count = 0", "reason = 'not a code'")
        copy("web_searches_result_count", "web_searches", "outcome = 'FAILED'", "reason = 'TIMEOUT'")
        copy("web_searches_result_count", "web_searches", "result_count = 9")
        copy("web_searches_http_status", "web_searches", "http_status = 99")
        copy("web_searches_unresponsive_array", "web_searches", "unresponsive = '{}'")
        copy("web_search_results_search_fk", "web_search_results", "seq = 2", "channel_id = '$other'")
        copy("web_search_results_pkey", "web_search_results")
        copy("web_search_results_seq", "web_search_results", "seq = 9")
        copy("web_search_results_url_format", "web_search_results", "seq = 2", "url = 'https://a.example.test/한글'")
        copy("web_page_versions_content_key", "web_page_versions", "version_no = 2")
        copy("web_page_versions_version_key", "web_page_versions", "content_hash = '${"0".repeat(64)}'")
        val second = arrayOf("version_no = 2", "content_hash = '${"0".repeat(64)}'")
        copy("web_page_versions_body", "web_page_versions", *second, "body = ' '")
        copy("web_page_versions_body", "web_page_versions", *second, "body = repeat('a', 100001)")
        copy("web_page_versions_provider", "web_page_versions", *second, "provider = 'SEARXNG'")
        copy("web_page_versions_url_format", "web_page_versions", *second, "final_url = 'ftp://a.example.test/'")
        copy("web_page_reads_message_fk", "web_page_reads", "channel_id = '$other'")
        copy("web_page_reads_outcome", "web_page_reads", "version_id = NULL")
        copy("web_page_reads_outcome", "web_page_reads", "outcome = 'FAILED'", "reason = 'TIMEOUT'")
        copy("web_page_reads_outcome", "web_page_reads", "outcome = 'FAILED'", "version_id = NULL")

        // 다른 채널의 답변이 이 채널의 원문을 가리키지 못한다
        val otherAnswer = newAnswer(newConversation(port, session, other))
        copy("web_page_reads_version_fk", "web_page_reads", "channel_id = '$other'", "message_id = '$otherAnswer'")
    }

    private fun rejected(expected: String, sql: String) {
        val failure = assertThrows(RuntimeException::class.java, { jdbc.sql(sql).update() }, sql)
        assertTrue(failure is DataIntegrityViolationException || "append-only" in failure.message.orEmpty(), "$failure")
        assertTrue(expected in failure.message.orEmpty(), "$expected: ${failure.message}")
    }

    private fun read(
        text: String,
        finalUrl: WebUrl = url,
        title: String? = null,
        publishedAt: Instant? = null,
        truncated: Boolean = false,
        answerId: UUID = answer,
    ) = log.addRead(
        answerId, PageProvider.HTTP, url,
        PageOutcome.Read(WebPage(finalUrl, "text/html", title, publishedAt, text, truncated)),
    )

    private fun count(table: String) = jdbc.count("$table WHERE channel_id = ?", channel)

    private fun newAnswer(conversationId: UUID = conversation): UUID {
        val sent = sendMessage(port, session, conversationId)
        return UUID.fromString(readEvents(sent.body()).first().second!!.at("/answer/messageId").asString())
    }
}
