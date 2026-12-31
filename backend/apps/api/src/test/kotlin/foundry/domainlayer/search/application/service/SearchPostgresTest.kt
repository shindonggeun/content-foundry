package foundry.domainlayer.search.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.search.adapter.out.persistence.FIND_SEEN_SINCE_SQL
import foundry.domainlayer.search.adapter.out.persistence.JdbcSearchLog
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.SearchResult
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.UnresponsiveEngine
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.hash.sha256Hex
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.newChannel
import foundry.support.newConversation
import foundry.support.readEvents
import foundry.support.request
import foundry.support.sendMessage
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.net.http.HttpResponse
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** P2-29 과 V16: 검색 결과와 읽어 저장한 원문이 갈리고, 기록은 고칠 수 없다. */
@PostgresApiTest
@ExtendWith(OutputCaptureExtension::class)
class SearchPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val log: SearchLog,
    private val pages: ReadPages,
    private val transactions: TransactionTemplate,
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
    fun `hosted citations appear in web activity without creating evidence`() {
        log.addSearch(answer, SearchProvider.CHATGPT, query, SearchOutcome.Found(listOf(SearchResult(url, "인용", "", null))))
        val body = Contracts.json.readTree(activityOf(answer).body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("WebActivity"), body))
        assertEquals("CHATGPT", body.at("/searches/0/provider").asString())
        assertEquals("인용", body.at("/searches/0/results/0/title").asString())
        assertEquals(url.value, body.at("/searches/0/results/0/url").asString())
        assertTrue(log.wasFound(newAnswer(), url, wholeConversation = true))
        assertFalse(log.wasFound(newAnswer(newConversation(port, session, channel)), url, wholeConversation = true))
        assertEquals(0, count("web_page_versions"))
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
        val activity = activity()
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
        assertTrue(log.wasFound(answer, url, wholeConversation = true))
        assertTrue(log.wasFound(next, WebUrl.parse("https://A.example.test/글#x")!!, wholeConversation = true))
        assertFalse(log.wasFound(answer, WebUrl.parse("https://a.example.test/")!!, wholeConversation = true))
        assertTrue(log.wasFound(answer, url, wholeConversation = false))
        assertFalse(log.wasFound(next, url, wholeConversation = false), "같은 대화의 다른 답변")
        val elsewhere = newAnswer(newConversation(port, session, channel))
        assertFalse(log.wasFound(elsewhere, url, wholeConversation = true), "같은 채널의 다른 대화")
        assertFalse(log.wasFound(UUID.randomUUID(), url, wholeConversation = true))
    }

    @Test
    fun `read text is stored by content`() {
        val published = Instant.parse("2026-12-01T00:00:00Z")
        val moved = WebUrl.parse("https://c.example.test/")!!
        read("본문 가", moved, "제목", published)
        read("본문 가")
        read("본문 나", truncated = true)
        read("본문 가")

        val reads = activity().reads
        val versions = reads.map { checkNotNull(it.version) }
        assertEquals(listOf(1, 1, 2, 1), versions.map { it.versionNo })
        assertEquals(sha256Hex("본문 가".toByteArray()), versions.first().contentHash)
        assertEquals(sha256Hex("본문 나".toByteArray()), versions[2].contentHash)
        assertEquals(listOf(PageProvider.HTTP to false, PageProvider.HTTP to true), listOf(0, 2).map { versions[it].provider to versions[it].truncated })
        assertEquals(
            listOf(PageProvider.HTTP, moved.value, "제목", published), reads.first().run { listOf(provider, finalUrl, title, publishedAt) },
        )
        assertEquals(versions[0].id, versions[3].id)
        assertEquals(2, count("web_page_versions"))
        val body = jdbc.sql("SELECT body FROM web_page_versions WHERE id = ?").param(versions[0].id)
        assertEquals("본문 가", body.query(String::class.java).single())

        // 버전은 채널마다 따로 센다
        val otherChannel = newChannel(port, session)
        val otherConversation = newConversation(port, session, otherChannel)
        val otherAnswer = newAnswer(otherConversation)
        read("본문 나", answerId = otherAnswer)
        assertEquals(1, activity(otherConversation, otherAnswer).reads.single().version?.versionNo)
    }

    /** 이동 목적지, 제목, 게시일은 본문이 아니라 그때 본 값이다. 옛 버전의 값으로 보이면 안 된다. */
    @Test
    fun `same text read again keeps what was seen this time`() {
        val (first, second) = listOf("https://b.example.test/", "https://c.example.test/").map { WebUrl.parse(it)!! }
        val published = Instant.parse("2026-12-01T00:00:00Z")
        read("본문", first, "옛 제목")
        read("본문", second, "새 제목", published)
        val reads = activity().reads
        assertEquals(1, reads.map { it.version?.id }.toSet().size)
        assertEquals(1, count("web_page_versions"))
        assertEquals(
            listOf(Triple(first.value, "옛 제목", null), Triple(second.value, "새 제목", published)),
            reads.map { Triple(it.finalUrl, it.title, it.publishedAt) },
        )
    }

    /** 결과를 먼저 읽으면 그 사이에 저장된 검색이 0건으로 보인다. */
    @Test
    fun `search saved while reading never looks empty`() {
        val saving = object : JdbcClient by jdbc {
            override fun sql(sql: String): JdbcClient.StatementSpec {
                log.addSearch(answer, SearchProvider.FAKE, query, SearchOutcome.Found(listOf(SearchResult(url, "제목", "", null))))
                return jdbc.sql(sql)
            }
        }
        val searches = JdbcSearchLog(saving, Contracts.json).findByAnswer(conversation, answer)!!.searches
        assertTrue(searches.isNotEmpty())
        assertEquals(setOf(1), searches.map { it.results.size }.toSet())
    }

    @Test
    fun `same page read at once is one version`() {
        concurrently(4) { read(if (it % 2 == 0) "짝" else "홀") }
        val versions = activity().reads.map { checkNotNull(it.version) }
        assertEquals(4, versions.size)
        assertEquals(setOf(1, 2), versions.map { it.versionNo }.toSet())
        assertEquals(2, count("web_page_versions"))
    }

    /** 근거 승인이 결정한 뒤 본문이 바뀌었는지 보는 조회(ADR-079). 그 시각까지의 마지막 읽기와 그 뒤의 읽기를 모두 본다. */
    @Test
    fun `versions seen since a moment include the last one before it`() {
        val other = WebUrl.parse("https://b.example.test/")!!
        listOf("앞", "그때").forEach { read(it) }
        val since = activity().reads.last().createdAt
        fun seen(channel: UUID = this.channel) = pages.findSeenSince(channel, setOf(url, other), since)
        val versions = { activity().reads.map { it.version?.id } }
        assertEquals(mapOf(url to setOf(versions()[1])), seen())
        read("그때")
        log.addRead(answer, PageProvider.HTTP, url, PageOutcome.Failed(ToolFailure.TIMEOUT))
        assertEquals(mapOf(url to setOf(versions()[1])), seen())
        listOf("뒤", "그때").forEach { read(it) }
        assertEquals(mapOf(url to setOf(versions()[1], versions()[4])), seen())
        assertEquals(emptyMap<WebUrl, Set<UUID>>(), seen(newChannel(port, session)))
        assertEquals(emptyMap<WebUrl, Set<UUID>>(), pages.findSeenSince(channel, emptySet(), since))
    }

    /** V39. 시각을 적지 않는 이전 앱의 읽기에도 트랜잭션을 시작한 때가 아니라 적은 때가 남는다. */
    @Test
    fun `reads saved without a time keep when they were saved`() {
        read("본문")
        val late = transactions.execute {
            repeat(2) {
                jdbc.sql(
                    """
                    INSERT INTO web_page_reads (id, channel_id, message_id, provider, url, url_hash, outcome, version_id, final_url)
                    SELECT gen_random_uuid(), channel_id, message_id, provider, url, url_hash, outcome, version_id, final_url
                    FROM web_page_reads WHERE channel_id = ? LIMIT 1
                    """,
                ).param(channel).update()
            }
            jdbc.sql("SELECT count(DISTINCT created_at) FROM web_page_reads WHERE channel_id = ? AND created_at > transaction_timestamp()")
                .param(channel).query(Int::class.java).single()
        }
        assertEquals(2, late)
    }

    /** 채널의 읽기 기록이 쌓여도 찾는 주소의 행만 읽는다. 채운 행은 되돌린다. */
    @Test
    fun `versions seen since a moment use the latest read index`() {
        read("본문")
        val plan = transactions.execute { status ->
            status.setRollbackOnly()
            jdbc.sql(
                """
                INSERT INTO web_page_reads (id, channel_id, message_id, provider, url, url_hash, outcome, version_id, final_url)
                SELECT gen_random_uuid(), channel_id, message_id, provider, url, encode(sha256(n::text::bytea), 'hex'), outcome,
                    version_id, final_url
                FROM web_page_reads, generate_series(1, 5000) n WHERE channel_id = ?
                """,
            ).param(channel).update()
            jdbc.sql("ANALYZE web_page_reads").update()
            jdbc.sql("EXPLAIN $FIND_SEEN_SINCE_SQL")
                .param("channelId", channel).param("hashes", arrayOf(url.hash))
                .param("since", OffsetDateTime.parse("2026-01-01T00:00:00Z"))
                .query(String::class.java).list().joinToString("\n")
        }
        assertEquals(2, Regex("web_page_reads_latest_idx").findAll(plan).count(), plan)
        assertFalse("Seq Scan on web_page_reads" in plan, plan)
    }

    @Test
    fun `failures keep their reason and nothing else`() {
        val engines = listOf(UnresponsiveEngine("google", "CAPTCHA"))
        log.addSearch(answer, SearchProvider.SEARXNG, query, SearchOutcome.Failed(ToolFailure.SEARCH_REJECTED, 403))
        log.addSearch(answer, SearchProvider.SEARXNG, query, SearchOutcome.Failed(ToolFailure.ENGINES_FAILED, unresponsive = engines))
        log.addRead(answer, PageProvider.HTTP, url, PageOutcome.Failed(ToolFailure.HTTP_STATUS, 999))
        log.addRead(answer, PageProvider.HTTP, url, PageOutcome.Failed(ToolFailure.BLOCKED_ADDRESS))
        val activity = activity()
        assertEquals(
            listOf(ToolFailure.SEARCH_REJECTED to 403, ToolFailure.ENGINES_FAILED to null),
            activity.searches.map { it.reason to it.httpStatus },
        )
        assertEquals("CAPTCHA", activity.searches[1].unresponsive.single().message)
        assertEquals(
            listOf(ToolFailure.HTTP_STATUS to 999, ToolFailure.BLOCKED_ADDRESS to null),
            activity.reads.map { it.reason to it.httpStatus },
        )
        activity.reads.forEach { assertEquals(listOf(PageProvider.HTTP, null, null), listOf(it.provider, it.version, it.finalUrl)) }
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
        assertNull(log.findByAnswer(newConversation(port, session, channel), answer))
        assertNull(log.findByAnswer(conversation, question))
        assertEquals(2, activity().run { searches.size + reads.size })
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
        copy("web_page_versions_url_format", "web_page_versions", *second, "url = 'ftp://a.example.test/'")
        copy("web_page_reads_message_fk", "web_page_reads", "channel_id = '$other'")
        copy("web_page_reads_provider", "web_page_reads", "provider = 'SEARXNG'")
        copy("web_page_reads_url_format", "web_page_reads", "final_url = 'ftp://a.example.test/'")
        copy("web_page_reads_outcome", "web_page_reads", "version_id = NULL")
        copy("web_page_reads_outcome", "web_page_reads", "final_url = NULL")
        val failed = arrayOf("outcome = 'FAILED'", "reason = 'TIMEOUT'", "version_id = NULL", "final_url = NULL")
        copy("web_page_reads_outcome", "web_page_reads", *failed, "version_id = version_id")
        copy("web_page_reads_outcome", "web_page_reads", *failed, "final_url = url")
        copy("web_page_reads_outcome", "web_page_reads", *failed, "reason = NULL")
        copy("web_page_reads_outcome", "web_page_reads", *failed, "title = '제목'")
        copy("web_page_reads_outcome", "web_page_reads", *failed, "published_at = now()")

        // 다른 채널의 답변이 이 채널의 원문을 가리키지 못한다
        val otherAnswer = newAnswer(newConversation(port, session, other))
        copy("web_page_reads_version_fk", "web_page_reads", "channel_id = '$other'", "message_id = '$otherAnswer'")
    }

    /** PostgreSQL 은 제약이 거절한 행을 오류 문장에 그대로 적는다. 부른 쪽이 예외를 통째로 적어도 값은 나오지 않아야 한다. */
    @ParameterizedTest
    @CsvSource("web_searches, query", "web_search_results, title", "web_page_versions, body", "web_page_reads, title")
    fun `record that is refused does not tell its values`(table: String, column: String, output: CapturedOutput) {
        val constraint = "refuse_${UUID.randomUUID().toString().take(8)}"
        jdbc.sql("ALTER TABLE $table ADD CONSTRAINT $constraint CHECK ($column <> 'canary') NOT VALID").update()
        val failure = try {
            assertThrows(RuntimeException::class.java) {
                log.addSearch(
                    answer, SearchProvider.FAKE, SearchQuery.parse("canary")!!,
                    SearchOutcome.Found(listOf(SearchResult(url, "canary", "canary", null))),
                )
                read("canary", title = "canary")
            }
        } finally {
            jdbc.sql("ALTER TABLE $table DROP CONSTRAINT $constraint").update()
        }
        assertTrue("DataIntegrityViolationException" in failure.message.orEmpty(), "$failure")
        assertFalse("canary" in failure.stackTraceToString(), failure.stackTraceToString())
        assertFalse("canary" in output.all, output.all)
    }

    /** P2-26, P2-29. 외부에 접속하지 않는 가짜로 메시지부터 기록까지 이어 본다. */
    @Test
    fun `message that searches is answered and its activity is read by members`() {
        val events = readEvents(sendMessage(port, session, conversation, text = "검색: 바다").body())
        val notices = events.filter { it.first == "tool" }.map { it.second!! }
        assertEquals(
            listOf("search_web STARTED", "search_web DONE", "read_page STARTED", "read_page DONE"),
            notices.map { "${it["tool"].asString()} ${it["state"].asString()}" },
        )
        notices.forEach { assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("AnswerToolEvent"), it)) }
        val message = events.last().second!!["message"]
        assertEquals("COMPLETED", message.at("/answer/state").asString())

        val viewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }.openSession(port)
        listOf(session, viewer).forEach { reader ->
            val response = activityOf(message["messageId"].asString(), reader)
            assertEquals(200, response.statusCode(), response.body())
            val body = Contracts.json.readTree(response.body())
            assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("WebActivity"), body))
            assertEquals(listOf("바다", 3), body.at("/searches/0").run { listOf(this["query"].asString(), this["results"].size()) })
            assertEquals(body.at("/searches/0/results/0/url"), body.at("/reads/0/url"))
            assertEquals("FAKE", body.at("/reads/0/version/provider").asString())
            assertFalse("가짜 원문입니다" in response.body(), "본문은 내보내지 않는다")
        }
    }

    @Test
    fun `failed activity follows the contract too`() {
        val answered = readEvents(sendMessage(port, session, conversation, text = "검색: 실패").body()).last().second!!
        val id = answered.at("/message/messageId").asString()
        log.addRead(UUID.fromString(id), PageProvider.HTTP, url, PageOutcome.Failed(ToolFailure.HTTP_STATUS, 404))
        val body = Contracts.json.readTree(activityOf(id).body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("WebActivity"), body))
        assertEquals("SEARCH_UNAVAILABLE", body.at("/searches/0/reason").asString())
        assertEquals("HTTP_STATUS 404", body.at("/reads/0").run { "${this["reason"].asString()} ${this["httpStatus"].asInt()}" })
    }

    @Test
    fun `activity is found only through a readable answer`() {
        val question = jdbc.sql("SELECT id FROM conversation_messages WHERE conversation_id = ? AND role = 'USER'")
            .param(conversation).query(UUID::class.java).single()
        val stranger = jdbc.addUser(passwords).openSession(port)
        val body = Contracts.json.readTree(activityOf(answer).body())
        assertEquals(listOf(0, 0), listOf(body["searches"].size(), body["reads"].size()))
        assertError(404, "RESOURCE_NOT_FOUND", activityOf(answer, stranger))
        assertError(404, "RESOURCE_NOT_FOUND", activityOf(question))
        assertError(404, "RESOURCE_NOT_FOUND", activityOf(UUID.randomUUID()))
        assertError(404, "RESOURCE_NOT_FOUND", activityOf(answer, of = newConversation(port, session, channel)))
        assertError(400, "VALIDATION_FAILED", activityOf("canary"), "messageId")
        val anonymous = request(port, "GET", "/api/v1/conversations/$conversation/messages/$answer/web-activity")
        assertEquals(401, anonymous.statusCode())
    }

    private fun activityOf(message: Any, reader: TestSession = session, of: UUID = conversation): HttpResponse<String> =
        request(port, "GET", "/api/v1/conversations/$of/messages/$message/web-activity", *reader.headers)

    private fun activity(of: UUID = conversation, answerId: UUID = answer) = checkNotNull(log.findByAnswer(of, answerId))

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
