package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.randomKey
import foundry.support.request
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 소재 출처와 후보의 API. DB 제약은 `PostgresMigrationTest`, 예약 실행은 [DiscoveryRunPostgresTest] 가 본다. P2-21, P2-25 */
@PostgresApiTest
class TopicCandidatePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    @Test
    fun `candidate is stored once for a key`() {
        val key = randomKey()
        val body = """{"kind":"IDEA","question":"AI는 왜 물을 많이 쓸까?","memo":"첫 줄\n둘째 줄","link":"https://news.example/1",
            "ratings":{"INTEREST":0,"EDUCATIONAL_VALUE":4}}"""
        val created = add(body, key)
        assertEquals(201, created.statusCode(), created.body())
        val candidate = created.json("AddedTopicCandidate").also { assertEquals(false, it["merged"].asBoolean()) }["candidate"]
        assertEquals("/api/v1/topic-candidates/${candidate.id()}", created.headers().firstValue("Location").orElseThrow())
        assertEquals(listOf("OPEN", "첫 줄\n둘째 줄"), listOf("status", "memo").map { candidate[it].asString() })
        assertEquals(12 to 40, candidate.score())
        assertEquals(
            listOf(0, null, 12, null, null), candidate["score"]["components"].values().map { it["points"].intOrNull() },
            "매기지 않은 항목은 0점이 아니다",
        )
        assertEquals(created.body(), add(body, key).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", add(body.replace("IDEA", "MANUAL"), key))

        val detail = get(candidate.id()).json("TopicCandidateDetail")
        assertEquals(candidate, detail["candidate"])
        val signal = detail["signals"].values().single()
        assertEquals(
            listOf("IDEA", "AI는 왜 물을 많이 쓸까?", "https://news.example/1"),
            listOf("kind", "title", "link").map { signal[it].asString() },
        )
        assertTrue(signal["source"].isNull && signal["publishedAt"].isNull)
        assertEquals(listOf("TOPIC_CANDIDATE_CREATED"), audits())
    }

    /** P2-21. 상태는 그대로 두고 신호와 점수만 더한다. */
    @Test
    fun `the same question in other words joins the candidate`() {
        val first = newCandidate("해저 케이블은 어떻게 고칠까", ""","ratings":{"INTEREST":2,"EVIDENCE_ACCESS":5}""")
        assertEquals(200, act(first, "reject").statusCode())

        val joined = add("""{"kind":"MANUAL","question":"어떻게 해저케이블을 고칠까요?","memo":"메모","ratings":{"INTEREST":4}}""")
        assertEquals(200, joined.statusCode(), joined.body())
        val body = joined.json("AddedTopicCandidate")
        assertTrue(body["merged"].asBoolean())
        val candidate = body["candidate"]
        assertEquals(
            listOf("$first", "해저 케이블은 어떻게 고칠까", "REJECTED", "메모"),
            listOf("candidateId", "question", "status", "memo").map { candidate[it].asString() },
        )
        assertEquals(40 to 45, candidate.score(), "항목마다 나중에 매긴 점수다")

        val third = add("""{"kind":"MANUAL","question":"해저 케이블 어떻게 고칠까","memo":"다른 메모"}""")
        assertEquals("메모", third.json("AddedTopicCandidate")["candidate"]["memo"].asString())
        assertEquals(3, get(first).json("TopicCandidateDetail")["signals"].size())
        assertEquals(1, jdbc.count("topic_candidates WHERE channel_id = ?", channel))
        assertEquals(
            listOf("TOPIC_CANDIDATE_CREATED", "TOPIC_CANDIDATE_REJECTED", "TOPIC_CANDIDATE_MERGED", "TOPIC_CANDIDATE_MERGED"),
            audits(),
        )
    }

    @Test
    fun `rows that break a rule are refused`() {
        fun refused(path: String, body: String) = assertError(400, "VALIDATION_FAILED", add(body), path)
        refused("/question", """{"kind":"MANUAL","question":"${"가".repeat(201)}"}""")
        refused("/question", """{"kind":"MANUAL","question":"숨은\u202E글자"}""")
        refused("/kind", """{"kind":"RSS","question":"질문"}""")
        refused("/link", """{"kind":"MANUAL","question":"질문","link":"javascript:alert(1)"}""")
        refused("/ratings/INTEREST", """{"kind":"MANUAL","question":"질문","ratings":{"INTEREST":6}}""")
        refused("/ratings/VIEWS", """{"kind":"MANUAL","question":"질문","ratings":{"VIEWS":1}}""")
        refused("/score", """{"kind":"MANUAL","question":"질문","score":100}""")
        assertEquals(0, jdbc.count("topic_candidates WHERE channel_id = ?", channel))
    }

    @Test
    fun `csv joins its own rows and the stored ones, or nothing is stored`() {
        newCandidate("이미 있는 질문")
        val key = randomKey()
        val csv = "question,memo,link\n이미 있는 질문?,,\n새 질문은 왜 어려울까,메모,https://news.example/1\n왜 새 질문은 어려울까,,\n"
        val imported = importCsv(csv, key)
        assertEquals(200, imported.statusCode(), imported.body())
        val counts = imported.json("ImportedTopicCandidates")
        assertEquals(1 to 2, counts["created"].asInt() to counts["merged"].asInt())
        assertEquals(imported.body(), importCsv(csv, key).body())
        assertEquals(2 to 4, stored())
        assertEquals(listOf("TOPIC_CANDIDATE_CREATED", "TOPIC_CANDIDATES_IMPORTED"), audits())

        val broken = importCsv("question,memo,link\n멀쩡한 질문,,\n,,\n질문,,ftp://news.example\n")
        assertError(422, "UNPROCESSABLE_REQUEST", broken, "/csv/3", "/csv/4")
        assertEquals(2 to 4, stored())
    }

    /** 목록에 없는 전이는 모두 거절한다. DROPPED 는 골랐다가 제외한 후보다. */
    @ParameterizedTest
    @CsvSource(
        "OPEN, select, SELECTED", "OPEN, hold, HOLD", "OPEN, reject, REJECTED",
        "HOLD, select, SELECTED", "HOLD, hold,", "HOLD, reject, REJECTED",
        "REJECTED, select,", "REJECTED, hold, HOLD", "REJECTED, reject,",
        "SELECTED, select,", "SELECTED, hold,", "SELECTED, reject, REJECTED",
        "DROPPED, select,", "DROPPED, hold,", "DROPPED, reject,",
    )
    fun `candidate changes only along the table`(from: String, action: String, to: String?) {
        val candidate = newCandidate("질문", ""","memo":"메모"""")
        when (from) {
            "HOLD" -> listOf("hold")
            "REJECTED" -> listOf("reject")
            "SELECTED" -> listOf("select")
            "DROPPED" -> listOf("select", "reject")
            else -> emptyList()
        }.forEach { assertEquals(200, act(candidate, it).statusCode()) }
        val before = rows()

        val response = act(candidate, action)
        if (to == null) {
            assertError(409, "TOPIC_CANDIDATE_STATE_CONFLICT", response)
            assertEquals(before, rows())
            return
        }
        assertEquals(200, response.statusCode(), response.body())
        val changed = response.json("TopicCandidate")
        assertEquals(to, changed["status"].asString())
        assertEquals(changed, get(candidate).json("TopicCandidateDetail")["candidate"])
        val topics = jdbc.sql("SELECT title, brief, status FROM topics WHERE channel_id = ?").param(channel)
            .query { rs, _ -> listOf(1, 2, 3).map(rs::getString) }.list()
        val expected = when {
            to == "SELECTED" -> listOf(listOf("질문", "메모", "TRIAGED"))
            from == "SELECTED" -> listOf(listOf("질문", "메모", "REJECTED"))
            else -> emptyList()
        }
        assertEquals(expected, topics)
        assertEquals(expected.isEmpty(), changed["topicId"].isNull)
    }

    /** 주제에 콘텐츠를 만들었으면 되돌릴 수 없다. */
    @Test
    fun `a chosen candidate with a content stays chosen`() {
        val candidate = newCandidate("질문")
        val chosen = act(candidate, "select").json("TopicCandidate")
        newContent(port, session, UUID.fromString(chosen["topicId"].asString()))
        val before = rows()
        assertError(409, "TOPIC_CANDIDATE_STATE_CONFLICT", act(candidate, "reject"))
        assertEquals(before, rows())
    }

    /** 제외가 주제를 기다리는 사이 커밋된 콘텐츠를 보지 못하면 반려한 주제에 콘텐츠가 남는다. */
    @Test
    fun `rejecting waits for a content being created and then refuses`() {
        val candidate = newCandidate("질문")
        val topic = act(candidate, "select").json("TopicCandidate")["topicId"].asString()
        TestPostgres.connect().use { creating ->
            creating.autoCommit = false
            creating.createStatement().use {
                it.executeQuery("SELECT 1 FROM topics WHERE id = '$topic' FOR SHARE")
                it.executeUpdate(
                    "INSERT INTO contents (id, channel_id, topic_id, state) VALUES (gen_random_uuid(), '$channel', '$topic', 'DRAFT')",
                )
            }
            val rejecting = CompletableFuture.supplyAsync { act(candidate, "reject") }
            await().atMost(Duration.ofSeconds(10)).until { creating.blocksAnother() }
            creating.commit()
            assertError(409, "TOPIC_CANDIDATE_STATE_CONFLICT", rejecting.get(10, TimeUnit.SECONDS))
        }
        assertEquals(1, jdbc.count("topics WHERE channel_id = ? AND status = 'TRIAGED'", channel))
    }

    @Test
    fun `selecting at the same time makes one topic`() {
        val candidate = newCandidate("질문")
        val key = randomKey()
        val same = concurrently(4) { act(candidate, "select", key) }
        assertEquals(setOf(200 to same.first().body()), same.map { it.statusCode() to it.body() }.toSet())
        val others = concurrently(4) { act(candidate, "select") }
        assertEquals(setOf(409), others.map { it.statusCode() }.toSet())
        assertEquals(1, jdbc.count("topics WHERE channel_id = ?", channel))
        assertEquals(listOf("TOPIC_CANDIDATE_CREATED", "TOPIC_CANDIDATE_SELECTED"), audits())
    }

    /** 확인하지 못한 항목은 만점의 40% 로 본다. 낮게 매긴 후보가 아무것도 모르는 후보보다 뒤다. */
    @Test
    fun `candidates are listed by rank page by page`() {
        newCandidate("낮음", ""","ratings":{"INTEREST":1}""")
        newCandidate("모름 하나")
        newCandidate("모름 둘")
        newCandidate("높음", ""","ratings":{"VISUAL_POTENTIAL":3}""")
        val held = newCandidate("보류").also { assertEquals(200, act(it, "hold").statusCode()) }
        val pages = generateSequence(list("?limit=2")) { page ->
            page["nextCursor"].takeUnless { it.isNull }?.let { list("?limit=2&cursor=${it.asString()}") }
        }.toList()
        assertEquals(listOf(2, 2, 1), pages.map { it["items"].size() })
        assertEquals(listOf("높음", "모름 하나", "모름 둘", "보류", "낮음"), pages.flatMap { it.questions() })
        assertEquals(listOf("$held"), list("?status=HOLD")["items"].values().map { it["candidateId"].asString() })
        listOf("status" to "NEW", "cursor" to "1").forEach { (name, value) ->
            val response = request(port, "GET", "$CHANNELS/$channel/topic-candidates?$name=$value", *session.headers)
            assertError(400, "VALIDATION_FAILED", response, name)
        }
    }

    @Test
    fun `source is registered once and archived for good`() {
        val key = randomKey()
        val created = register("HTTPS://News.Example/rss#top", key)
        assertEquals(201, created.statusCode(), created.body())
        val source = created.json("TopicSource")
        assertEquals("https://news.example/rss", source["url"].asString())
        assertEquals(created.body(), register("HTTPS://News.Example/rss#top", key).body())
        assertError(422, "UNPROCESSABLE_REQUEST", register("https://news.example/rss"), "/url")
        assertError(422, "UNPROCESSABLE_REQUEST", register("https://169.254.169.254/latest"), "/url")
        assertEquals(listOf(source), sources())

        val id = source["sourceId"].asString()
        val archived = archive(id).also { assertEquals(200, it.statusCode(), it.body()) }.json("TopicSource")
        assertEquals(archived, archive(id).json("TopicSource"), "두 번 보관해도 처음 시각이다")
        assertEquals(emptyList<JsonNode>(), sources())
        assertEquals(201, register("https://news.example/rss").statusCode())
        assertEquals(listOf("TOPIC_SOURCE_REGISTERED", "TOPIC_SOURCE_ARCHIVED", "TOPIC_SOURCE_REGISTERED"), audits())
    }

    /** 세고 넣는 사이에 다른 등록이 끼면 한도를 넘는다. */
    @Test
    fun `channel has at most twenty sources`() {
        repeat(17) { assertEquals(201, register("https://news.example/$it").statusCode()) }
        val statuses = concurrently(6) { register("https://news.example/last-$it").statusCode() }
        assertEquals(mapOf(201 to 3, 422 to 3), statuses.groupingBy { it }.eachCount())
        assertEquals(20, sources().size)
    }

    /** P2-25. 멤버가 아니면 채널과 후보가 있는지도 알 수 없다(ADR-020). */
    @Test
    fun `roles decide who may read and change`() {
        val candidate = newCandidate("질문")
        val source = register("https://news.example/rss").json("TopicSource")["sourceId"].asString()
        val reads = listOf(
            "$CHANNELS/$channel/topic-sources", "$CHANNELS/$channel/topic-candidates", "$CHANNELS/$channel/discovery-runs",
            "/api/v1/topic-candidates/$candidate",
        )
        val edits: List<(TestSession) -> HttpResponse<String>> = listOf(
            { add("""{"kind":"MANUAL","question":"다른 질문"}""", session = it) },
            { importCsv("question,memo,link\n다른 질문,,\n", session = it) },
            { act(candidate, "select", session = it) },
            { act(candidate, "hold", session = it) },
            { act(candidate, "reject", session = it) },
        )
        val settings: List<(TestSession) -> HttpResponse<String>> =
            listOf({ register("https://news.example/2", session = it) }, { archive(source, it) })

        val outsider = jdbc.addUser(passwords).openSession(port)
        val hidden = reads.map { request(port, "GET", it, *outsider.headers) } + (edits + settings).map { it(outsider) }
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        val missing = act(UUID.randomUUID(), "select", session = outsider)
        assertEquals(setOf(errorWithoutTraceId(missing)), hidden.map(::errorWithoutTraceId).toSet())

        val viewer = member("VIEWER")
        reads.forEach { assertEquals(200, request(port, "GET", it, *viewer.headers).statusCode(), it) }
        val before = rows()
        (edits + settings).forEach { assertError(403, "CHANNEL_ACCESS_DENIED", it(viewer)) }
        val editor = member("EDITOR")
        settings.forEach { assertError(403, "CHANNEL_ACCESS_DENIED", it(editor)) }
        assertEquals(before, rows())
        assertEquals(200, act(candidate, "select", session = editor).statusCode())
    }

    private fun member(role: String) = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)

    private fun add(body: String, key: String = randomKey(), session: TestSession = this.session) =
        post("$CHANNELS/$channel/topic-candidates", key, body, session)

    /** 만든 후보의 ID. [extra] 는 본문에 덧붙일 JSON 이다. */
    private fun newCandidate(question: String, extra: String = ""): UUID {
        val response = add("""{"kind":"MANUAL","question":"$question"$extra}""")
        assertEquals(201, response.statusCode(), response.body())
        return response.json("AddedTopicCandidate")["candidate"].id()
    }

    private fun importCsv(csv: String, key: String = randomKey(), session: TestSession = this.session) =
        post("$CHANNELS/$channel/topic-candidates/import", key, Contracts.json.writeValueAsString(mapOf("csv" to csv)), session)

    private fun act(candidate: UUID, action: String, key: String = randomKey(), session: TestSession = this.session) =
        post("/api/v1/topic-candidates/$candidate/$action", key, null, session)

    private fun register(url: String, key: String = randomKey(), session: TestSession = this.session) = post(
        "$CHANNELS/$channel/topic-sources", key, Contracts.json.writeValueAsString(mapOf("name" to "출처", "url" to url)), session,
    )

    private fun archive(source: String, session: TestSession = this.session) =
        request(port, "PUT", "/api/v1/topic-sources/$source/archive", *session.headers)

    private fun post(path: String, key: String, body: String?, session: TestSession) =
        request(port, "POST", path, *session.headers, "Idempotency-Key", key, body = body)

    private fun get(candidate: UUID) = request(port, "GET", "/api/v1/topic-candidates/$candidate", *session.headers)

    private fun list(query: String): JsonNode =
        request(port, "GET", "$CHANNELS/$channel/topic-candidates$query", *session.headers).json("TopicCandidatePage")

    private fun sources(): List<JsonNode> = request(port, "GET", "$CHANNELS/$channel/topic-sources", *session.headers)
        .json("TopicSourceList")["items"].values().toList()

    /** 본문이 [schema] 에 맞는지도 본다. */
    private fun HttpResponse<String>.json(schema: String): JsonNode = Contracts.json.readTree(body()).also {
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), it), body())
    }

    private fun JsonNode.id() = UUID.fromString(this["candidateId"].asString())

    private fun JsonNode.score() = this["score"].let { it["points"].asInt() to it["knownMaximum"].asInt() }

    private fun JsonNode.questions() = this["items"].values().map { it["question"].asString() }

    private fun JsonNode.intOrNull() = takeUnless { it.isNull }?.asInt()

    /** 후보와 신호의 수. */
    private fun stored() =
        jdbc.count("topic_candidates WHERE channel_id = ?", channel) to jdbc.count("discovery_signals WHERE channel_id = ?", channel)

    /** 거절한 요청이 아무것도 바꾸지 않았는지 비교할 행. */
    private fun rows(): List<String?> =
        listOf("topic_candidates", "topics", "topic_sources", "audit_log", "idempotent_requests").flatMap {
            jdbc.sql("SELECT to_jsonb(t)::text FROM $it t WHERE channel_id = ? ORDER BY 1").param(channel)
                .query(String::class.java).list()
        }

    private fun audits(): List<String?> = jdbc
        .sql("SELECT action FROM audit_log WHERE channel_id = ? AND action LIKE 'TOPIC_%' ORDER BY created_at")
        .param(channel).query(String::class.java).list()

    private companion object {
        const val CHANNELS = "/api/v1/channels"
    }
}
