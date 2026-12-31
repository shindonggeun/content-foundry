package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.content.application.service.answerOf
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.SourceVersion
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.decideEvidence
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID

private const val REPORT = "https://example.org/report"
private const val OTHER = "https://example.net/other"
private const val NOTE = "표를 확인했다"

/** P2-56. 조사 결과를 조회하고 그 값으로 근거를 승인하는 API. 판정의 규칙은 EvidenceApprovalPostgresTest 가 본다. */
@PostgresApiTest
class EvidenceApprovalApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val writer: ClaimPackWriter,
    private val log: SearchLog,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val channel = newChannel(port, session)
    private val topic = newTopic(port, session, channel)
    private val answer = jdbc.answerOf(port, session, channel).messageId

    /** 주소가 다른 원문 둘이 지지하는 사실 주장. 두 회차 모두 검토했다. */
    private val sources = listOf(REPORT, OTHER).associateBy { read(it) }
    private val fact = claim("끊어진 해저 케이블은 수리선이 잇는다.", *sources.keys.map(::ClaimEvidence).toTypedArray())

    init {
        listOf(1, 2).forEach { save(it, fact) }
    }

    /** 조회한 사람이 VIEWER 여도 같은 값이다. 결정한 사람과 메모는 조회에 없다. */
    @ParameterizedTest
    @ValueSource(strings = ["APPROVE", "REJECT"])
    fun `values from the query are sent back and recorded`(decision: String) {
        val viewer = member("VIEWER")
        val shown = research(session = viewer)
        assertEquals("[]", shown.latest()["approvalProblems"].toString())
        assertTrue(shown["lastDecision"].isNull && shown.latest()["effectiveApprovalId"].isNull)
        val before = state()

        val decided = decide(shown.body("decision" to decision, "notes" to NOTE), session = member("REVIEWER")).json("Approval", 201)
        val expected = mapOf(
            "subjectId" to "$topic", "subjectVersion" to "2", "subjectHash" to shown.latest()["evidenceSubjectHash"].asString(),
            "decision" to decision,
        )
        assertEquals(expected, expected.mapValues { (name, _) -> decided[name].asString() })
        assertEquals(1, jdbc.count("approvals WHERE id = ? AND notes = ?", UUID.fromString(decided["approvalId"].asString()), NOTE))

        val after = research(session = viewer)
        val last = after["lastDecision"]
        assertEquals(setOf("approvalId", "researchRevision", "decision", "decidedAt"), last.propertyNames().toSet())
        listOf("approvalId", "decision", "decidedAt").forEach { assertEquals(decided[it], last[it], it) }
        assertEquals(2, last["researchRevision"].asInt())
        assertEquals(if (decision == "APPROVE") last["approvalId"].asString() else null, after.effective())
        assertFalse(NOTE in after.toString() || "actorId" in after.toString())
        assertEquals(before, state())
        assertRecorded(1)
    }

    @Test
    fun `the same key answers the first decision`() {
        val key = randomKey()
        val body = research().body()
        val first = decide(body, key = key).also { it.json("Approval", 201) }
        decide(research().body("decision" to "REJECT")).json("Approval", 201)
        assertEquals(first.body(), decide(body, key = key).also { assertEquals(201, it.statusCode()) }.body())
        val others = listOf("decision" to "REJECT", "subjectVersion" to 1, "lastDecisionId" to randomId(), "notes" to NOTE)
        others.forEach { assertError(409, "IDEMPOTENCY_CONFLICT", decide(body + it, key = key)) }
        assertError(409, "IDEMPOTENCY_CONFLICT", decide(body, key = key, topic = newTopic(port, session, channel)))
        assertRecorded(2)
    }

    @Test
    fun `only the latest research and the last decision the reviewer saw can be approved`() {
        val shown = research()
        val past = research("?researchRevision=1")
        assertTrue(past.latest()["approvalProblems"].isNull && past.latest()["effectiveApprovalId"].isNull)
        assertEquals("2", past["latestRevision"].asString())
        val body = shown.body()
        val stale = listOf(
            body + past.body(), body + ("subjectVersion" to 1), body + ("subjectVersion" to 3), body + ("subjectHash" to "0".repeat(64)),
            body + ("lastDecisionId" to randomId()),
        )
        stale.forEach { assertError(409, "APPROVAL_STALE", decide(it)) }
        assertRecorded(0)

        // 반려하기 전에 조회한 화면은 승인하지 못한다. 반려는 마지막 결정을 보지 않는다
        repeat(2) { decide(body + ("decision" to "REJECT")).json("Approval", 201) }
        listOf(body, body - "lastDecisionId").forEach { assertError(409, "APPROVAL_STALE", decide(it)) }
        assertRecorded(2)
        assertEquals(decide(research().body()).id(), research().effective())
        // 유효한 승인이 있으면 새로 쓰지 않고 그 승인을 답한다. 새 메모도 남지 않는다
        assertEquals(research().effective(), decide(body + ("notes" to NOTE), session = member("REVIEWER")).id())
        assertEquals(0, jdbc.count("approvals WHERE channel_id = ? AND notes IS NOT NULL", channel))
        assertRecorded(3)
    }

    /** 원문이 교체돼도 주장의 상태는 검토한 때의 값이다. 승인을 막는 이유는 조회와 422 가 같다. */
    @Test
    fun `the query tells why the approval would be refused`() {
        decide(research().body()).json("Approval", 201)
        read(OTHER, "바뀐 안내")
        val replaced = research()
        assertEquals("SUPPORTED", replaced.latest()["claims"][0]["verificationStatus"].asString())
        assertEquals(null, replaced.effective())
        assertRefused(replaced, "/claims/0")

        save(3, claim("의견", type = ClaimType.OPINION), claim("근거가 없는 주장"))
        assertRefused(research(), "/claims/1")
        // 빠진 반박이 200개를 넘어 다 보일 수 없어도 조회는 된다
        val refuting = ClaimEvidence(sources.keys.first(), "첫 문단", EvidenceRelation.REFUTES)
        save(4, *Array(200) { claim("반박이 있는 주장 $it", refuting) })
        save(5, claim("반박이 있는 주장", refuting))
        save(6, claim("의견", type = ClaimType.OPINION))
        val omitted = research()
        assertEquals(200 to 201, omitted.latest().run { this["omittedRefutations"].size() to this["omittedRefutationCount"].asInt() })
        assertRefused(omitted, "/omittedRefutations")
        assertRecorded(1)

        save(7, fact)
        jdbc.sql("UPDATE topics SET status = 'HOLD' WHERE id = ?").param(topic).update()
        assertEquals(listOf("topicId", "/claims/0", "/omittedRefutations"), research().problems())
        assertError(422, "UNPROCESSABLE_REQUEST", decide(research().body()), "topicId")
        decide(research().body("decision" to "REJECT")).json("Approval", 201)
        assertRecorded(2)
    }

    @ParameterizedTest
    @ValueSource(strings = ["RESEARCHED", "REPLACED", "REJECTED"])
    fun `an approval that ended is not shown as effective`(change: String) {
        val id = decide(research().body()).id()
        assertEquals(id, research().effective())
        when (change) {
            "RESEARCHED" -> save(3, fact)
            "REPLACED" -> read(REPORT, "바뀐 안내").also { read(REPORT) }
            else -> decide(research().body("decision" to "REJECT")).json("Approval", 201)
        }
        val after = research()
        assertEquals(null, after.effective())
        assertEquals(emptyList<String>(), after.problems())
        assertEquals(change == "REJECTED", after["lastDecision"]["approvalId"].asString() != id)
        // 지금의 값으로 다시 승인하면 유효하다
        val renewed = decide(after.body()).id()
        assertEquals(renewed, research().effective())
        assertFalse(renewed == id)
    }

    /** 유효한 승인은 주제의 상태를 보지 않는다. 다시 승인할 수 없는 이유는 따로 나온다. */
    @Test
    fun `a held topic keeps its approval but takes no new one`() {
        val id = decide(research().body()).id()
        jdbc.sql("UPDATE topics SET status = 'HOLD' WHERE id = ?").param(topic).update()
        val held = research()
        assertEquals(id, held.effective())
        assertRefused(held, "topicId")
        decide(held.body("decision" to "REJECT")).json("Approval", 201)
        assertEquals(null, research().effective())
    }

    /** 처음의 201 을 다시 답하기 전에 지금의 역할을 본다. */
    @Test
    fun `the same key is refused once the reviewer lost the role`() {
        val reviewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "REVIEWER") }
        val session = reviewer.openSession(port)
        val key = randomKey()
        val body = research().body()
        decide(body, key, session).json("Approval", 201)
        jdbc.sql("UPDATE channel_members SET role = 'EDITOR' WHERE channel_id = ? AND user_id = ?").params(channel, reviewer.id).update()
        assertError(403, "CHANNEL_ACCESS_DENIED", decide(body, key, session))
        jdbc.sql("DELETE FROM channel_members WHERE channel_id = ? AND user_id = ?").params(channel, reviewer.id).update()
        assertError(404, "RESOURCE_NOT_FOUND", decide(body, key, session))
        assertRecorded(1)
    }

    @Test
    fun `reviewers decide and outsiders see nothing`() {
        val body = research().body()
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val hidden = listOf(topic, UUID.randomUUID()).map { decide(body, session = stranger, topic = it) }
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        listOf("VIEWER", "EDITOR").forEach { assertError(403, "CHANNEL_ACCESS_DENIED", decide(body, session = member(it))) }

        val path = "/api/v1/topics/$topic/evidence-approvals"
        val sent = Contracts.json.writeValueAsString(body)
        val key = arrayOf("Idempotency-Key", randomKey())
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "POST", path, "Cookie", session.cookie, *key, body = sent))
        assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *session.headers, body = sent), "Idempotency-Key")
        assertError(400, "VALIDATION_FAILED", decideEvidence(port, session, "1", sent), "topicId")
        // 계약의 schema 로 적지 않은 글자다
        listOf("a\u0000", "a\tb", "a\u202Eb").forEach { assertError(400, "VALIDATION_FAILED", decide(body + ("notes" to it)), "/notes") }
        assertRecorded(0)
    }

    /** 새로 쓸 결정만 막는다. 이미 유효한 승인을 다시 승인하면 쓰지 않으므로 그 승인을 답한다. */
    @Test
    fun `an archived channel takes no new decision`() {
        val archive = "/api/v1/channels/$channel/archive"
        fun archived(action: () -> Unit) {
            assertEquals(204, request(port, "PUT", archive, *session.headers).statusCode())
            action()
            assertEquals(204, request(port, "DELETE", archive, *session.headers).statusCode())
        }
        val key = randomKey()
        archived {
            val shown = research()
            assertEquals(emptyList<String>(), shown.problems())
            listOf("APPROVE", "REJECT").forEach {
                assertError(409, "CONTENT_STATE_CONFLICT", decide(shown.body("decision" to it), key = key))
            }
        }
        assertRecorded(0)
        val approved = decide(research().body(), key = key)
        archived {
            assertEquals(approved.id(), research().effective())
            assertEquals(approved.id(), decide(research().body()).id())
            assertError(409, "CONTENT_STATE_CONFLICT", decide(research().body("decision" to "REJECT")))
        }
        assertRecorded(1)
    }

    /** [address] 를 읽은 원문 버전. */
    private fun read(address: String, body: String = "해저 케이블 안내"): UUID {
        val url = checkNotNull(WebUrl.parse(address))
        log.addRead(answer, PageProvider.HTTP, url, PageOutcome.Read(WebPage(url, "text/html", "제목", null, body, truncated = false)))
        val latest = "channel_id = ? AND url_hash = ? AND outcome = 'OK' ORDER BY created_at DESC LIMIT 1"
        return jdbc.sql("SELECT version_id FROM web_page_reads WHERE $latest").params(channel, url.hash).query(UUID::class.java).single()
    }

    private fun ClaimEvidence(source: UUID) = ClaimEvidence(source, "첫 문단", EvidenceRelation.SUPPORTS)

    private fun claim(statement: String, vararg evidence: ClaimEvidence, type: ClaimType = ClaimType.FACT) =
        Claim(ClaimSubject(UUID.randomUUID(), 1, statement, "해저 광케이블", type), evidence.toList())

    /** 지지하는 근거를 모두 검토한 회차. */
    private fun save(number: Int, vararg claims: Claim) {
        val research = ResearchRevision(channel, topic, number)
        val reviews = claims.flatMap { claim -> claim.evidence.filter { it.relation == EvidenceRelation.SUPPORTS }.map { claim to it } }
            .map { (claim, evidence) ->
                val url = checkNotNull(WebUrl.parse(sources.getValue(evidence.sourceVersionId)))
                SourceReview(
                    research, EvidenceKey(claim.subject, evidence.sourceVersionId, evidence.locator),
                    SourceVersion(PageProvider.HTTP, url, originId = evidence.sourceVersionId, superseded = false),
                    locatorConfirmed = true, rightsConfirmed = true, expiresAt = null, EvidenceFinding.DIRECT,
                )
            }
        writer.save(ClaimPack(research, claims.toList()), reviews)
    }

    private fun research(query: String = "", session: TestSession = this.session): JsonNode =
        request(port, "GET", "/api/v1/topics/$topic/research$query", *session.headers).json("TopicResearch")

    private fun JsonNode.latest(): JsonNode = this["research"]

    private fun JsonNode.effective(): String? = latest()["effectiveApprovalId"].takeUnless { it.isNull }?.asString()

    private fun JsonNode.problems(): List<String> = latest()["approvalProblems"].values().map { it["path"].asString() }

    /** 조회가 준 값을 그대로 옮긴 요청. */
    private fun JsonNode.body(vararg changes: Pair<String, Any?>): Map<String, Any?> = mapOf(
        "decision" to "APPROVE", "subjectVersion" to latest()["researchRevision"].asInt(),
        "subjectHash" to latest()["evidenceSubjectHash"].asString(),
        "lastDecisionId" to this["lastDecision"].takeUnless { it.isNull }?.get("approvalId")?.asString(),
    ) + changes

    private fun decide(
        body: Map<String, Any?>, key: String = randomKey(), session: TestSession = this.session, topic: UUID = this.topic,
    ): HttpResponse<String> {
        val sent = Contracts.json.writeValueAsString(body)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("EvidenceApprovalRequest"), Contracts.json.readTree(sent)))
        return decideEvidence(port, session, topic, sent, key)
    }

    private fun HttpResponse<String>.id(): String = json("Approval", 201)["approvalId"].asString()

    /** 조회가 답한 이유가 [paths] 이고, 그대로 승인하면 422 가 같은 위치와 문구를 준다. */
    private fun assertRefused(shown: JsonNode, vararg paths: String) {
        assertEquals(paths.toList(), shown.problems())
        val response = decide(shown.body())
        assertError(422, "UNPROCESSABLE_REQUEST", response, *paths)
        assertEquals(shown.latest()["approvalProblems"], Contracts.json.readTree(response.body())["details"])
    }

    private fun randomId() = "${UUID.randomUUID()}"

    /** 저장한 결정과 감사 기록의 수. */
    private fun assertRecorded(expected: Int) {
        assertEquals(expected, jdbc.count("approvals WHERE kind = 'EVIDENCE' AND channel_id = ?", channel))
        assertEquals(expected, jdbc.count("audit_log WHERE action LIKE 'EVIDENCE\\_%' AND channel_id = ?", channel))
    }

    /** 결정이 바꾸면 안 되는 것. */
    private fun state() = listOf("jobs", "outbox_events", "contents", "claim_pack_seals", "claim_evidence_reviews", "web_page_reads")
        .map { jdbc.count("$it WHERE channel_id = ?", channel) } +
        jdbc.sql("SELECT status FROM topics WHERE id = ?").param(topic).query(String::class.java).single()

    private fun member(role: String): TestSession =
        jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
}
