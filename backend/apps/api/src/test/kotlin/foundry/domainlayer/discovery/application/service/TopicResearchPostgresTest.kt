package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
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
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.hash.sha256Hex
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.newTopic
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private const val BODY = "합성 원문 본문. 응답에 나오면 안 된다."

/** #48. 저장한 조사 회차를 HTTP 로 읽는다. 외부 요청은 없다. */
@PostgresApiTest
class TopicResearchPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val writer: ClaimPackWriter,
) {
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var topic: UUID
    private val subject = ClaimSubject(UUID.randomUUID(), 2, "해저 케이블을 수리한다.", "선박", ClaimType.FACT)

    @BeforeEach
    fun createTopic() {
        session = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, session)
        topic = newTopic(port, session, channel)
    }

    @Test
    fun `a topic without research has no revision`() {
        val body = read()
        assertEquals("$topic", body["topicId"].asString())
        assertTrue(body["latestRevision"].isNull && body["research"].isNull)
        assertError(404, "RESOURCE_NOT_FOUND", get("?researchRevision=1"))
    }

    @Test
    fun `the latest sealed revision is read with its saved sources and reviews`() {
        val first = page("https://example.org/report")
        val second = page("https://example.org/report", version = 2)
        val fake = page("https://example.net/fake", PageProvider.FAKE)
        val expiry = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        save(1, listOf(first), listOf(review(1, first)))
        val question = Claim(subject.copy(claimId = UUID.randomUUID(), type = ClaimType.QUESTION), listOf(fake))
        save(2, listOf(second), listOf(review(2, second, expiry)), question)
        // 다른 주제의 회차는 세지 않는다
        val other = newTopic(port, session, channel)
        save(3, listOf(first), emptyList(), topic = other)

        val body = read()
        assertEquals(2, body["latestRevision"].asInt())
        val research = body["research"]
        assertEquals(2, research["researchRevision"].asInt())
        val (claim, asked) = research["claims"].values().toList()
        assertEquals(
            listOf("${subject.claimId}", "2", subject.statement, subject.scope, "FACT", "SUPPORTED"),
            listOf("claimId", "version", "statement", "scope", "type", "verificationStatus").map { claim[it].asString() },
        )
        val evidence = claim["evidence"].single()
        assertEquals(
            listOf("${second.sourceVersionId}", second.locator, "SUPPORTS", "https://example.org/report", "HTTP", "2"),
            listOf("sourceVersionId", "locator", "relation", "url", "provider", "versionNo").map { evidence[it].asString() },
        )
        val fetchedAt = jdbc.sql("SELECT fetched_at FROM web_page_versions WHERE id = ?").param(second.sourceVersionId)
            .query { row, _ -> row.getTimestamp(1).toInstant() }.single()
        assertEquals(fetchedAt, Instant.parse(evidence["fetchedAt"].asString()))
        val review = evidence["review"]
        assertEquals(
            listOf("AUTHORITATIVE", "true", "true", "false", "${second.sourceVersionId}"),
            listOf("finding", "locatorConfirmed", "rightsConfirmed", "superseded", "originId").map { review[it].asString() },
        )
        assertEquals(expiry, Instant.parse(review["expiresAt"].asString()))
        assertEquals("UNAVAILABLE", asked["verificationStatus"].asString())
        assertEquals("FAKE", asked["evidence"].single()["provider"].asString())
        assertTrue(asked["evidence"].single()["review"].isNull)

        val earlier = read("?researchRevision=1")
        assertEquals(2 to 1, earlier["latestRevision"].asInt() to earlier["research"]["researchRevision"].asInt())
        assertEquals("${first.sourceVersionId}", earlier.evidence()["sourceVersionId"].asString())
        assertError(404, "RESOURCE_NOT_FOUND", get("?researchRevision=3"))
    }

    @Test
    fun `an expired review is stale and a proposed address is replaced by the saved one`() {
        val item = page("https://example.org/report")
        save(1, listOf(item), listOf(review(1, item, Instant.parse("2026-01-01T00:00:00Z"))))
        assertEquals("STALE", read().claim()["verificationStatus"].asString())

        val proposed = ClaimEvidence(item.sourceVersionId, item.locator, item.relation, "https://example.net/proposed")
        save(2, listOf(proposed), listOf(review(2, item)))
        val replaced = read()
        assertEquals("UNAVAILABLE", replaced.claim()["verificationStatus"].asString())
        assertEquals("https://example.org/report", replaced.evidence()["url"].asString())
        assertFalse("proposed" in get().body())
    }

    @Test
    fun `any member reads it and outsiders cannot tell it exists`() {
        val item = page("https://example.org/report")
        save(1, listOf(item), listOf(review(1, item)))
        val viewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }.openSession(port)
        assertEquals(1, read(session = viewer)["latestRevision"].asInt())

        // 다른 채널의 OWNER 이고 관리자여도 이 채널의 멤버가 아니다
        val outsider = jdbc.addUser(passwords, admin = true).openSession(port).also { newChannel(port, it) }
        val hidden = get(session = outsider)
        assertError(404, "RESOURCE_NOT_FOUND", hidden)
        val missing = request(port, "GET", "/api/v1/topics/${UUID.randomUUID()}/research", *outsider.headers)
        assertEquals(errorWithoutTraceId(missing), errorWithoutTraceId(hidden))
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/topics/$topic/research"))
    }

    @Test
    fun `malformed parameters are refused and reading writes nothing`() {
        val item = page("https://example.org/report")
        save(1, listOf(item), listOf(review(1, item)))
        val tables = listOf("jobs", "outbox_events", "approvals", "audit_log")
        val before = tables.map { jdbc.count("$it WHERE channel_id = ?", channel) }
        listOf("", "0", "01", "2147483648", "1&researchRevision=2").forEach {
            assertError(400, "VALIDATION_FAILED", get("?researchRevision=$it"), "researchRevision")
        }
        assertError(400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/topics/1/research", *session.headers), "topicId")
        assertEquals(1, read()["latestRevision"].asInt())
        assertEquals(before, tables.map { jdbc.count("$it WHERE channel_id = ?", channel) })
    }

    private fun get(query: String = "", session: TestSession = this.session): HttpResponse<String> =
        request(port, "GET", "/api/v1/topics/$topic/research$query", *session.headers)

    /** 스키마를 지키고 원문의 본문이 없는 200 응답. */
    private fun read(query: String = "", session: TestSession = this.session): JsonNode {
        val response = get(query, session)
        assertEquals(200, response.statusCode(), response.body())
        assertFalse(BODY in response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("TopicResearch"), body))
        return body
    }

    private fun JsonNode.claim() = this["research"]["claims"].single()

    private fun JsonNode.evidence() = claim()["evidence"].single()

    private fun page(address: String, provider: PageProvider = PageProvider.HTTP, version: Int = 1): ClaimEvidence {
        val id = UUID.randomUUID()
        val url = checkNotNull(WebUrl.parse(address))
        val body = "$BODY $version"
        jdbc.sql(
            """
            INSERT INTO web_page_versions
                (id, channel_id, url, url_hash, version_no, content_hash, provider, media_type, body, truncated)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'text/plain', ?, false)
            """,
        ).params(id, channel, url.value, url.hash, version, sha256Hex(body.toByteArray()), provider.name, body).update()
        return ClaimEvidence(id, "첫 문단", EvidenceRelation.SUPPORTS, url.value)
    }

    private fun save(
        number: Int,
        evidence: List<ClaimEvidence>,
        reviews: List<SourceReview>,
        vararg others: Claim,
        topic: UUID = this.topic,
    ) = writer.save(ClaimPack(ResearchRevision(channel, topic, number), listOf(Claim(subject, evidence), *others)), reviews)

    /** 원천 ID 는 원문 버전마다 하나다. */
    private fun review(number: Int, item: ClaimEvidence, expiresAt: Instant? = null) = SourceReview(
        ResearchRevision(channel, topic, number),
        EvidenceKey(subject, item.sourceVersionId, item.locator),
        SourceVersion(PageProvider.HTTP, checkNotNull(WebUrl.parse(checkNotNull(item.url))), item.sourceVersionId, superseded = false),
        locatorConfirmed = true, rightsConfirmed = true, expiresAt, EvidenceFinding.AUTHORITATIVE,
    )
}
