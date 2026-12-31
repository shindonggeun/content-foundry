package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.global.hash.stableHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newConversation
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** P2-60. 조사 실행을 조회한다. 단계를 옮기는 앱은 아직 없어 진행한 실행은 SQL 로 만든다. V42 의 제약은 PostgresMigrationTest 가 본다. */
@PostgresApiTest
@Timeout(60)
class ResearchRunApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val packs: ClaimPackWriter,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val channel = newChannel(port, session)
    private val topic = newTopic(port, session, channel)

    /** 내부에서만 쓰는 값과 시작한 사람은 내지 않는다. */
    @Test
    fun `an accepted run is read by every member`() {
        assertEquals(emptyList<JsonNode>(), runs())
        val job = start()
        val viewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }.openSession(port)
        val run = runs(session = viewer).single()
        val names = Contracts.openApi.at("/components/schemas/ResearchRun/properties").propertyNames().toSet()
        assertEquals(names, run.propertyNames().toSet())
        val expected = mapOf(
            "runId" to "$job", "status" to "READY", "startedBy" to "USER", "baseResearchRevision" to "0", "stage" to "COLLECT",
            "rewriteCount" to "0",
        )
        assertEquals(expected, expected.mapValues { (name, _) -> run[name].asString() })
        val empty = listOf("conversationId", "researchRevision", "draftMessageId", "outcome", "holdReason", "endedAt")
        assertEquals(empty, empty.filter { run[it].isNull })
        assertTrue(run["heldClaims"].isEmpty)
    }

    /** 작업과 실행의 상태는 따로다. 보류한 실행의 작업은 성공이고, 실패한 작업의 실행은 끝나지 않은 채 남는다. */
    @Test
    fun `each state is answered as it was stored`() {
        val conversation = newConversation(port, session, channel)
        val answer = answerIn(conversation)
        packs.save(
            ClaimPack(
                ResearchRevision(channel, topic, 1),
                listOf(Claim(ClaimSubject(UUID.randomUUID(), 1, "수리선은 멋지다.", "범위", ClaimType.OPINION), emptyList())),
            ),
            emptyList(),
        )
        val completed = add("2026-06-03T00:00:00Z")
        change(
            completed, "stage = 'DONE', rewrite_count = 1, conversation_id = '$conversation', claims_message_id = '$answer', " +
                "research_revision = 1, draft_message_id = '$answer', outcome = 'COMPLETED', ended_at = '2026-06-03T01:00:00Z'",
        )
        val held = add("2026-06-02T00:00:00Z")
        val claims = """[{"claim":0,"evidence":1,"reason":"QUOTE_NOT_FOUND","statement":"첫 주장"},
            {"claim":3,"evidence":null,"reason":"NO_EVIDENCE","statement":"넷째 주장"}]"""
        change(
            held, "stage = 'VERIFY', rewrite_count = 2, outcome = 'HELD', hold_reason = 'UNSUPPORTED_CLAIMS', " +
                "held_claims = '$claims', ended_at = '2026-06-02T01:00:00Z'",
        )
        val failed = add("2026-06-01T00:00:00Z", status = "FAILED")
        val asking = newConversation(port, session, channel)
        change(
            failed, "stage = 'REWRITE', rewrite_count = 1, conversation_id = '$asking', open_message_id = '${answerIn(asking)}', " +
                "open_generation = 1",
        )

        val (first, second, third) = runs()
        assertEquals(listOf(completed, held, failed).map { "$it" }, listOf(first, second, third).map { it["runId"].asString() })
        assertFields(
            first, "status" to "SUCCEEDED", "stage" to "DONE", "rewriteCount" to "1", "conversationId" to "$conversation",
            "researchRevision" to "1", "draftMessageId" to "$answer", "outcome" to "COMPLETED", "holdReason" to null,
            "createdAt" to "2026-06-03T00:00:00Z", "endedAt" to "2026-06-03T01:00:00Z",
        )
        assertTrue(first["heldClaims"].isEmpty)
        assertFields(
            second, "status" to "SUCCEEDED", "stage" to "VERIFY", "rewriteCount" to "2", "conversationId" to null,
            "researchRevision" to null, "outcome" to "HELD", "holdReason" to "UNSUPPORTED_CLAIMS", "endedAt" to "2026-06-02T01:00:00Z",
        )
        assertEquals(Contracts.json.readTree(claims), second["heldClaims"])
        assertFields(
            third, "status" to "FAILED", "stage" to "REWRITE", "conversationId" to "$asking", "draftMessageId" to null,
            "outcome" to null, "endedAt" to null,
        )
    }

    /** 실행을 끝낸 커밋과 작업의 완료는 다른 트랜잭션이다. 그 사이 멈췄거나 취소된 작업에도 실행의 결과가 남는다. */
    @Test
    fun `a run keeps its outcome when its job did not succeed`() {
        val stopped = listOf("CANCELLED", "NEEDS_RECONCILIATION").onEach {
            change(add(status = it), "outcome = 'HELD', hold_reason = 'TOPIC_CLOSED', ended_at = '2026-06-01T01:00:00Z'")
        }
        assertEquals(stopped.toSet(), runs().map { it["status"].asString() }.toSet())
        runs().forEach { assertFields(it, "outcome" to "HELD", "endedAt" to "2026-06-01T01:00:00Z") }
    }

    /** 뒤의 버전이 더한 단계와 이유는 그대로 답하고, 모르는 필드는 내보내지 않는다. */
    @Test
    fun `values of a later version do not break the list`() {
        val claims = """[{"claim":1,"evidence":null,"reason":"FUTURE_PROBLEM","statement":"주장","url":"https://news.example/1"}]"""
        change(
            add(), "stage = 'FUTURE_STAGE', outcome = 'HELD', hold_reason = 'FUTURE_REASON', held_claims = '$claims', ended_at = now()",
        )
        val run = runs().single()
        assertFields(run, "stage" to "FUTURE_STAGE", "holdReason" to "FUTURE_REASON")
        val shown = """[{"claim":1,"evidence":null,"reason":"FUTURE_PROBLEM","statement":"주장"}]"""
        assertEquals(Contracts.json.readTree(shown), run["heldClaims"])
    }

    @Test
    fun `pages keep the order and stay inside the topic`() {
        val sibling = newTopic(port, session, channel)
        add(topic = sibling)
        // 이전 앱이 접수한 작업에는 실행 행이 없다
        addJob(topic)
        val same = "2026-06-02T00:00:00.123456Z"
        val tied = List(3) { "${add(same)}" }.sortedDescending()
        val expected = listOf("${add("2026-06-03T00:00:00Z")}") + tied + "${add("2026-06-01T00:00:00Z")}"
        assertEquals(expected, runs().map { it["runId"].asString() })

        val pages = generateSequence(page("limit=2")) { last ->
            last["nextCursor"].takeUnless { it.isNull }?.let { page("limit=2&cursor=${it.asString()}") }
        }.toList()
        assertEquals(listOf(2, 2, 1), pages.map { it["items"].size() })
        assertEquals(expected, pages.flatMap { it["items"].values() }.map { it["runId"].asString() })
        assertTrue(page("limit=5")["nextCursor"].isNull)
    }

    @Test
    fun `outsiders cannot tell a topic from a missing one`() {
        start()
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val hidden = listOf(topic, UUID.randomUUID()).map { get(session = stranger, topic = it) }
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/topics/$topic/research-runs"))
    }

    private fun start(): UUID {
        val headers = arrayOf(*session.headers, "Idempotency-Key", randomKey())
        val accepted = request(port, "POST", "/api/v1/topics/$topic/research-jobs", *headers, body = """{"subjectVersion":0}""")
        return UUID.fromString(accepted.json("JobAccepted", 202)["jobId"].asString())
    }

    private fun get(query: String = "", session: TestSession = this.session, topic: UUID = this.topic): HttpResponse<String> =
        request(port, "GET", "/api/v1/topics/$topic/research-runs?$query", *session.headers)

    private fun page(query: String, session: TestSession = this.session): JsonNode = get(query, session).json("ResearchRunPage")

    private fun runs(session: TestSession = this.session): List<JsonNode> = page("", session)["items"].values().toList()

    private fun assertFields(run: JsonNode, vararg expected: Pair<String, String?>) =
        assertEquals(expected.toMap(), expected.associate { (name, _) -> name to run[name].takeUnless { it.isNull }?.asString() })

    private fun addJob(topic: UUID, status: String = "SUCCEEDED"): UUID = UUID.randomUUID().also {
        jdbc.sql(
            """
            INSERT INTO jobs (id, channel_id, subject_type, subject_id, topic_id, subject_version, type, parameter_hash, status, trace_id)
            VALUES (?, ?, 'TOPIC', ?, ?, 0, 'TOPIC_RESEARCH', ?, ?, 'trace')
            """,
        ).params(it, channel, topic, topic, stableHash("$it"), status).update()
    }

    /** 접수한 시각을 정한 실행. */
    private fun add(createdAt: String = "2026-06-01T00:00:00Z", status: String = "SUCCEEDED", topic: UUID = this.topic): UUID =
        addJob(topic, status).also {
            jdbc.sql(
                """
                INSERT INTO research_runs (id, channel_id, topic_id, base_research_revision, started_by, requested_by, created_at)
                VALUES (?, ?, ?, 0, 'USER', ?, ?)
                """,
            ).params(it, channel, topic, owner.id, Instant.parse(createdAt).atOffset(ZoneOffset.UTC)).update()
        }

    private fun change(run: UUID, set: String) =
        assertEquals(1, jdbc.sql("UPDATE research_runs SET $set WHERE id = ?").param(run).update())

    /** 대화에 넣은 끝난 답변. */
    private fun answerIn(conversation: UUID): UUID = UUID.randomUUID().also {
        jdbc.sql(
            """
            INSERT INTO conversation_messages
                (id, channel_id, conversation_id, seq, role, body, state, provider, model, omitted_messages, finished_at)
            VALUES (?, ?, ?, 1, 'ASSISTANT', '답', 'COMPLETED', 'FAKE', 'fake-text-1', 0, now())
            """,
        ).params(it, channel, conversation).update()
    }
}
