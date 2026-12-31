package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.discovery.application.port.out.ClaimEvidenceAsset
import foundry.domainlayer.discovery.application.port.out.ClaimEvidenceAssetReader
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newConversation
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.readEvents
import foundry.support.request
import foundry.support.sendMessage
import foundry.support.whileFailing
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val REPORT = "https://example.org/report"
private const val OTHER = "https://example.net/other"
private const val COPY = "https://example.com/copy"

/** P2-41~43. 사람이 원문을 보고 검토한 결과를 다음 조사 회차로 저장한다. 원문은 합성 글이고 외부 요청은 없다. */
@PostgresApiTest
@ExtendWith(OutputCaptureExtension::class)
class ResearchReviewPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val log: SearchLog,
    private val writer: ClaimPackWriter,
    private val links: ClaimEvidenceAssetReader,
) {
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var topic: UUID

    /** 원문을 읽은 답변. */
    private lateinit var answer: UUID
    private val subject = ClaimSubject(UUID.randomUUID(), 2, "끊어진 해저 케이블은 수리선이 잇는다.", "해저 광케이블", ClaimType.FACT)

    @BeforeEach
    fun createTopic() {
        session = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, session)
        topic = newTopic(port, session, channel)
        answer = answerIn(channel)
    }

    @Test
    fun `two independent sources support the claim in a new revision`() {
        val report = read(REPORT)
        val other = read(OTHER)
        save(evidence(report), evidence(other))
        val before = state()

        val expiry = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        val sources = listOf(source(report), source(other))
        val response = review(1, sources, item(0), item(1, expiresAt = expiry))
        val saved = response.json("ResearchReviewed", 201)
        assertEquals("$topic" to 2, saved["topicId"].asString() to saved["researchRevision"].asInt())
        val location = response.headers().firstValue("Location").orElseThrow()
        assertEquals("/api/v1/topics/$topic/research?researchRevision=2", location)

        val claim = request(port, "GET", location, *session.headers).json("TopicResearch").claim()
        assertEquals("SUPPORTED", claim["verificationStatus"].asString())
        assertEquals("${subject.claimId}" to 2, claim["claimId"].asString() to claim["version"].asInt())
        val reviews = claim["evidence"].values().map { it["review"] }
        assertEquals(2, reviews.map { it["originId"].asString() }.toSet().size)
        assertEquals(listOf(false, false), reviews.map { it["superseded"].asBoolean() })
        assertTrue(reviews[0]["expiresAt"].isNull)
        assertEquals(expiry, Instant.parse(reviews[1]["expiresAt"].asString()))
        // 봉인한 앞 회차는 그대로다
        val first = research("?researchRevision=1").claim()
        assertEquals("UNAVAILABLE", first["verificationStatus"].asString())
        assertTrue(first["evidence"].values().all { it["review"].isNull })

        // 근거 묶음의 승인이 아니다
        assertEquals(before, state())
        listOf("jobs", "outbox_events", "approvals").forEach { assertEquals(0, jdbc.count("$it WHERE channel_id = ?", channel), it) }
        val details = jdbc.sql(
            "SELECT entity_type, entity_id, safe_details FROM audit_log WHERE action = 'RESEARCH_REVIEWED' AND channel_id = ?",
        ).param(channel).query { row, _ ->
            listOf(row.getString(1), row.getString(2)) to Contracts.json.readTree(row.getString(3))
        }.single()
        assertEquals(listOf("TOPIC", "$topic"), details.first)
        assertEquals(
            mapOf("researchRevision" to "2", "reviewCount" to "2", "sourceCount" to "2"),
            details.second.properties().associate { it.key to it.value.asString() },
        )
    }

    @Test
    fun `sources of one origin are counted once and the origin cannot be changed later`() {
        val report = read(REPORT)
        val copy = read(COPY)
        val other = read(OTHER)
        save(evidence(report), evidence(copy), evidence(other))

        val undecided = review(1, listOf(source(report)), item(0), item(1))
        assertRefused(undecided, "/sources")
        assertTrue("$copy" in undecided.body() && "$other" !in undecided.body() && "example" !in undecided.body())
        assertRefused(review(1, listOf(source(report), source(copy, sameAs = UUID.randomUUID())), item(0)), "/sources/1/sameOriginAs")
        assertEquals(0, jdbc.count("claim_source_origins WHERE channel_id = ?", channel))

        val grouped = listOf(source(report), source(copy, sameAs = report))
        review(1, grouped + source(other), item(0), item(1), item(2, finding = "UNCHECKED")).created(2)
        review(2, emptyList(), item(2, finding = "CONTEXT")).created(3)
        assertEquals("UNVERIFIED", research().claim()["verificationStatus"].asString(), "지지로 낸 근거가 배경이다")
        val origins = research().claim()["evidence"].values().map { it["review"]["originId"].asString() }
        assertEquals(listOf(true, false), listOf(origins[0] == origins[1], origins[0] == origins[2]))

        listOf(source(copy), source(copy, sameAs = other)).forEach { changed ->
            assertRefused(review(3, listOf(changed), item(1)), "/sources/0/sameOriginAs")
        }
        // 이미 정한 것과 같게 적으면 받는다
        review(3, grouped, item(1)).created(4)

        // 같은 원천 둘만으로는 충분하지 않다
        val alone = newTopic(port, session, channel)
        save(evidence(report), evidence(copy), topic = alone)
        review(1, grouped, item(0), item(1), topic = alone).created(2)
        assertEquals("INSUFFICIENT", research(topic = alone).claim()["verificationStatus"].asString())
    }

    @Test
    fun `sources decided in different topics are compared before they count as two`() {
        val report = read(REPORT)
        val copy = read(COPY)
        listOf(report, copy).forEach { version ->
            val alone = newTopic(port, session, channel)
            save(evidence(version), topic = alone)
            review(1, listOf(source(version)), item(0), topic = alone).created(2)
        }
        save(evidence(report), evidence(copy))
        val undecided = review(1, emptyList(), item(0), item(1))
        assertRefused(undecided, "/sources")
        assertTrue("$report" in undecided.body() && "$copy" in undecided.body())
        assertRefused(review(1, listOf(source(report), source(copy, sameAs = report)), item(0), item(1)), "/sources/1/sameOriginAs")
        assertEquals("UNAVAILABLE", research().claim()["verificationStatus"].asString())
        // 독립 원천으로 세지 않는 검토는 원천을 다시 묻지 않는다. 그래야 찾은 반증을 언제나 적을 수 있다
        val refuting = newTopic(port, session, channel)
        save(evidence(report), evidence(copy), topic = refuting)
        review(1, emptyList(), item(0, finding = "CONTEXT"), item(1, finding = "REFUTES"), topic = refuting).created(2)
        assertEquals("CONTRADICTED", research(topic = refuting).claim()["verificationStatus"].asString())
        assertRefused(review(2, emptyList(), item(0), topic = refuting), "/sources")
        review(1, listOf(source(report)), item(0)).created(2)
        // 0번은 앞에서 견줬으므로 새로 검토하는 원문만 적는다
        assertRefused(review(2, emptyList(), item(1)), "/sources")
        review(2, listOf(source(copy)), item(1)).created(3)
        assertEquals("SUPPORTED", research().claim()["verificationStatus"].asString())
    }

    @Test
    fun `a copy is grouped with a source this revision does not cite`() {
        val report = read(REPORT)
        val copy = read(COPY)
        val first = newTopic(port, session, channel)
        save(evidence(report), topic = first)
        save(evidence(copy))
        val grouped = listOf(source(copy, sameAs = report))
        assertRefused(review(1, grouped, item(0)), "/sources/0/sameOriginAs")
        review(1, listOf(source(report)), item(0), topic = first).created(2)
        review(1, grouped, item(0)).created(2)
        fun origin(topic: UUID) = research(topic = topic).claim()["evidence"].single()["review"]["originId"].asString()
        assertEquals(origin(first), origin(topic))

        // 다른 채널의 원문은 원천이 있어도 없는 것과 같다
        val elsewhere = newChannel(port, session)
        val page = WebPage(url(REPORT), "text/html", "제목", null, "합성 원문", truncated = false)
        log.addRead(answerIn(elsewhere), PageProvider.HTTP, url(REPORT), PageOutcome.Read(page))
        val foreign = jdbc.sql("SELECT id FROM web_page_versions WHERE channel_id = ?").param(elsewhere).query(UUID::class.java).single()
        jdbc.sql("INSERT INTO claim_source_origins (channel_id, source_version_id, origin_id) VALUES (?, ?, ?)")
            .params(elsewhere, foreign, UUID.randomUUID()).update()
        assertRefused(review(2, listOf(source(copy, sameAs = foreign)), item(0)), "/sources/0/sameOriginAs")
    }

    @Test
    fun `a review overrides only its own evidence and every gap blocks support`() {
        val report = read(REPORT)
        val other = read(OTHER)
        save(evidence(report), evidence(other))
        review(1, listOf(source(report), source(other)), item(0), item(1)).created(2)
        assertEquals("SUPPORTED", research().claim()["verificationStatus"].asString())

        // 이번에 적지 않은 0번의 검토는 이어진다
        val cases = listOf(
            item(1, rights = false) to "UNVERIFIED",
            item(1, located = false) to "UNAVAILABLE",
            item(1, finding = "UNCHECKED") to "UNVERIFIED",
            item(1, finding = "REFUTES") to "CONTRADICTED",
            item(1, finding = "PARTIAL") to "PARTIAL",
            item(1, finding = "AUTHORITATIVE") to "SUPPORTED",
            item(1, expiresAt = Instant.now().plusSeconds(4)) to "SUPPORTED",
        )
        cases.forEachIndexed { index, (changed, status) ->
            review(index + 2, listOf(source(other)), changed).created(index + 3)
            val claim = research().claim()
            assertEquals(status, claim["verificationStatus"].asString(), changed)
            assertEquals("DIRECT", claim["evidence"][0]["review"]["finding"].asString())
        }
        await().atMost(Duration.ofSeconds(15)).until { research().claim()["verificationStatus"].asString() == "STALE" }
        // 만료된 검토도 이어지고, 앞의 회차는 그때의 값 그대로다
        val latest = cases.size + 2
        review(latest, emptyList(), item(0, finding = "AUTHORITATIVE")).created(latest + 1)
        assertEquals("STALE", research().claim()["verificationStatus"].asString())
        val statuses = (2..latest).map { research("?researchRevision=$it").claim()["verificationStatus"].asString() }
        assertEquals(listOf("SUPPORTED") + cases.dropLast(1).map { it.second } + "STALE", statuses)
        assertEquals(1, research("?researchRevision=1").claim()["evidence"].values().map { it["review"].isNull }.toSet().size)
    }

    @Test
    fun `the page read most recently decides what is superseded`() {
        val report = read(REPORT, "처음 본문")
        val other = read(OTHER)
        save(evidence(report), evidence(other))
        review(1, listOf(source(report), source(other)), item(0), item(1)).created(2)
        assertEquals("SUPPORTED", research().claim()["verificationStatus"].asString())

        val changed = read(REPORT, "바뀐 본문")
        assertNotEquals(report, changed)
        fun superseded() = research().claim()["evidence"].values().map { it["review"]["superseded"].asBoolean() }
        assertEquals(listOf(false, false), superseded(), "봉인한 회차의 값은 바뀌지 않는다")
        // 다른 근거만 검토해도 이어진 검토의 교체 여부를 다시 정한다
        review(2, emptyList(), item(1)).created(3)
        assertEquals(listOf(true, false), superseded())
        assertEquals("STALE", research().claim()["verificationStatus"].asString())

        // 본문이 처음으로 돌아오면 번호가 작은 버전이 다시 최근이다
        assertEquals(report, read(REPORT, "처음 본문"))
        // 실패한 읽기와 다른 채널의 읽기는 보지 않는다
        log.addRead(answer, PageProvider.HTTP, url(REPORT), PageOutcome.Failed(ToolFailure.TIMEOUT))
        val elsewhere = WebPage(url(REPORT), "text/html", "제목", null, "다른 채널이 읽은 본문", truncated = false)
        log.addRead(answerIn(newChannel(port, session)), PageProvider.HTTP, url(REPORT), PageOutcome.Read(elsewhere))
        review(3, emptyList(), item(1)).created(4)
        assertEquals(listOf(false, false), superseded())
        assertEquals("SUPPORTED", research().claim()["verificationStatus"].asString())
    }

    @Test
    fun `another version of the same address inherits the origin`() {
        val old = read(REPORT, "처음 본문")
        val copy = read(COPY)
        save(evidence(old), evidence(copy))
        review(1, listOf(source(old), source(copy, sameAs = old)), item(0), item(1)).created(2)

        val new = read(REPORT, "바뀐 본문")
        val later = newTopic(port, session, channel)
        save(evidence(new), evidence(copy), topic = later)
        // 새 버전도 이 주제에서 처음 견준다
        assertRefused(review(1, emptyList(), item(0), item(1), topic = later), "/sources")
        assertRefused(review(1, listOf(source(new), source(copy)), item(0), item(1), topic = later), "/sources/0/sameOriginAs", "/sources/1/sameOriginAs")
        review(1, listOf(source(new), source(copy, sameAs = new)), item(0), item(1), topic = later).created(2)
        val origins = research(topic = later).claim()["evidence"].values().map { it["review"]["originId"].asString() }
        assertEquals(research().claim()["evidence"][0]["review"]["originId"].asString(), origins.toSet().single())
        assertEquals("INSUFFICIENT", research(topic = later).claim()["verificationStatus"].asString())
    }

    @Test
    fun `evidence that cannot be reviewed is refused where it is`() {
        val report = read(REPORT)
        val fake = read(OTHER, provider = PageProvider.FAKE)
        val elsewhere = read(COPY)
        save(evidence(report), evidence(report), evidence(fake))
        val ok = listOf(source(report))
        assertRefused(review(1, ok, item(0, claim = UUID.randomUUID())), "/reviews/0/claimId")
        assertRefused(review(1, ok, item(0), item(3)), "/reviews/1/evidenceIndex")
        assertRefused(review(1, ok, item(2)), "/reviews/0/evidenceIndex")
        assertRefused(review(1, ok, item(0), item(0)), "/reviews/1")
        assertRefused(review(1, ok, item(0), item(1)), "/reviews/1")
        assertRefused(review(1, ok, item(0, expiresAt = Instant.now().minusSeconds(1))), "/reviews/0/expiresAt")
        listOf(fake, elsewhere).forEach {
            assertRefused(review(1, ok + source(it), item(0)), "/sources/1/sourceVersionId")
        }
        assertReviewed(0)
    }

    @Test
    fun `only the latest revision can be reviewed`() {
        assertError(409, "VERSION_CONFLICT", review(1, emptyList(), item(0)))
        val report = read(REPORT)
        listOf(1, 2).forEach { save(evidence(report), number = it) }
        listOf(1, 3).forEach { assertError(409, "VERSION_CONFLICT", review(it, listOf(source(report)), item(0))) }
        assertReviewed(0)

        val results = concurrently(4) { review(2, listOf(source(report)), item(0, finding = listOf("DIRECT", "PARTIAL")[it % 2])) }
        assertEquals(1, results.count { it.statusCode() == 201 })
        results.filter { it.statusCode() != 201 }.forEach { assertError(409, "VERSION_CONFLICT", it) }
        assertReviewed(1)
        assertEquals(3, research()["latestRevision"].asInt())
    }

    @Test
    fun `two topics deciding the same new source agree on one origin`() {
        repeat(3) { round ->
            val report = read("$REPORT/$round")
            val other = read("$OTHER/$round")
            val topics = List(4) { newTopic(port, session, channel) }
            topics.forEach { save(evidence(report), evidence(other), topic = it) }
            val sources = listOf(source(report), source(other))
            concurrently(topics.size) { index ->
                // 넣는 순서가 달라도 서로 기다리다 멈추지 않는다
                review(1, if (index % 2 == 0) sources else sources.reversed(), item(0), item(1), topic = topics[index])
            }.forEach { it.created(2) }
            val origins = topics.map { topic ->
                research(topic = topic).claim()["evidence"].values().map { it["review"]["originId"].asString() }
            }
            assertEquals(1, origins.toSet().size)
            assertEquals(2, origins.first().toSet().size)
        }
    }

    @Test
    fun `same key saves once`() {
        val report = read(REPORT)
        save(evidence(report))
        val key = randomKey()
        val sources = listOf(source(report))
        val bodies = concurrently(4) { review(1, sources, item(0), key = key) }.onEach { it.created(2) }
        assertReviewed(1)
        review(2, emptyList(), item(0, finding = "PARTIAL")).created(3)
        // 새 회차가 생기고 주제를 반려해도 처음의 응답이다
        setStatus("REJECTED")
        val again = review(1, sources, item(0), key = key)
        assertEquals(1, (bodies + again).map { listOf(it.statusCode(), it.body(), it.headers().firstValue("Location")) }.toSet().size)
        val changed = listOf(
            review(1, sources, item(0, finding = "PARTIAL"), key = key), review(1, emptyList(), item(0), key = key),
            review(1, sources, item(0, expiresAt = Instant.now().plusSeconds(60)), key = key), review(2, sources, item(0), key = key),
        )
        changed.forEach { assertError(409, "IDEMPOTENCY_CONFLICT", it) }
        assertReviewed(2)
    }

    @Test
    fun `reviewers save and others are refused`() {
        val report = read(REPORT)
        save(evidence(report))
        val sources = listOf(source(report))
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val hidden = listOf(topic, UUID.randomUUID()).map { review(1, sources, item(0), topic = it, session = stranger) }
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        listOf("VIEWER", "EDITOR").forEach {
            assertError(403, "CHANNEL_ACCESS_DENIED", review(1, sources, item(0), session = member(it).openSession(port)))
        }
        listOf("HOLD", "REJECTED").forEach {
            setStatus(it)
            assertRefused(review(1, sources, item(0)), "topicId")
        }
        setStatus("RESEARCHING")
        val archive = "/api/v1/channels/$channel/archive"
        assertEquals(204, request(port, "PUT", archive, *session.headers).statusCode())
        assertError(409, "CONTENT_STATE_CONFLICT", review(1, sources, item(0)))
        assertReviewed(0)
        assertEquals(0, jdbc.count("claim_source_origins WHERE channel_id = ?", channel))
        assertEquals(204, request(port, "DELETE", archive, *session.headers).statusCode())

        val reviewer = member("REVIEWER")
        val reviewing = reviewer.openSession(port)
        val key = randomKey()
        review(1, sources, item(0), session = reviewing, key = key).created(2)
        changeRole(reviewer, "EDITOR")
        assertError(403, "CHANNEL_ACCESS_DENIED", review(1, sources, item(0), session = reviewing, key = key))
        assertReviewed(1)
    }

    /** 첫 요청은 주제나 채널의 원천을, 같은 키의 둘째 요청은 첫 요청을 기다린다. 둘 다 권한을 확인한 뒤에 멈춘다. */
    @ParameterizedTest
    @CsvSource("topic, EDITOR, RESEARCHING", "topic, '', RESEARCHING", "topic, '', HOLD", "origins, EDITOR, RESEARCHING")
    fun `role lost while waiting saves nothing`(held: String, role: String, status: String) {
        val report = read(REPORT)
        save(evidence(report))
        val reviewer = member("REVIEWER")
        val reviewing = reviewer.openSession(port)
        val key = randomKey()
        val lock = when (held) {
            "topic" -> "SELECT 1 FROM topics WHERE id = '$topic' FOR UPDATE"
            else -> "SELECT pg_advisory_xact_lock(hashtextextended('claim_source_origins:$channel', 0))"
        }
        val results = TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().execute(lock)
            val sent = List(2) {
                CompletableFuture.supplyAsync { review(1, listOf(source(report)), item(0), session = reviewing, key = key) }
            }
            await().atMost(Duration.ofSeconds(8)).until {
                val waiting = "pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'"
                holder.blocksAnother() && jdbc.count(waiting) == sent.size
            }
            changeRole(reviewer, role)
            if (held == "topic") holder.createStatement().execute("UPDATE topics SET status = '$status' WHERE id = '$topic'")
            holder.commit()
            sent.map { it.get(20, TimeUnit.SECONDS) }
        }
        results.forEach {
            if (role.isEmpty()) assertError(404, "RESOURCE_NOT_FOUND", it) else assertError(403, "CHANNEL_ACCESS_DENIED", it)
        }
        assertReviewed(0)
    }

    @ParameterizedTest
    @ValueSource(strings = ["claim_source_origins", "claim_evidence_reviews", "claim_pack_seals", "audit_log", "idempotent_requests"])
    fun `failure of any write leaves nothing`(table: String, output: CapturedOutput) {
        val report = read(REPORT)
        save(evidence(report))
        val key = randomKey()
        val sources = listOf(source(report))
        val event = if (table == "idempotent_requests") "UPDATE" else "INSERT"
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", review(1, sources, item(0), key = key))
        }
        assertReviewed(0)
        assertEquals(0, jdbc.count("claim_source_origins WHERE channel_id = ?", channel))
        assertFalse(subject.statement in output.all || REPORT in output.all)
        review(1, sources, item(0), key = key).created(2)
        assertReviewed(1)
    }

    @Test
    fun `files stay linked to the same evidence`() {
        val report = read(REPORT)
        val repeated = evidence(report)
        val images = List(2) { jdbc.addAsset(channel, kind = "IMAGE") }
        val before = listOf(
            ClaimEvidenceAsset(UUID.randomUUID(), 1, 1, images[0]), ClaimEvidenceAsset(UUID.randomUUID(), 1, 2, images[0]),
            ClaimEvidenceAsset(UUID.randomUUID(), 1, 2, images[1]),
        )
        val pack = ClaimPack(ResearchRevision(channel, topic, 1), listOf(Claim(subject, listOf(repeated, repeated))))
        writer.save(pack, emptyList(), before)
        review(1, listOf(source(report)), item(1)).created(2)

        val after = links.findAssets(ResearchRevision(channel, topic, 2))
        fun places(assets: List<ClaimEvidenceAsset>) = assets.map { Triple(it.claimPosition, it.evidencePosition, it.assetId) }.toSet()
        assertEquals(places(before), places(after))
        assertEquals(before.size, after.size)
        assertTrue(after.none { link -> link.id in before.map { it.id } })
        assertEquals(before.toSet(), links.findAssets(pack.revision).toSet())
    }

    @Test
    fun `claims dropped with their refutations are listed`() {
        val report = read(REPORT)
        val other = read(OTHER)
        fun claim(name: String, vararg evidence: ClaimEvidence, id: UUID = UUID.randomUUID()) =
            Claim(ClaimSubject(id, 1, name, "범위", ClaimType.FACT), evidence.toList())
        val refuting = evidence(report, relation = EvidenceRelation.REFUTES)
        val proposed = claim("제출한 반박", refuting, refuting, evidence(report, "둘째 문단", EvidenceRelation.REFUTES))
        val found = claim("검토한 반박", evidence(other))
        val plain = claim("반박이 없는 주장", evidence(report))
        val kept = claim("남은 주장", refuting)
        save(listOf(proposed, plain, kept, found), number = 1)
        assertTrue(omitted().isEmpty())
        review(1, listOf(source(other)), item(0, claim = found.subject.claimId, finding = "REFUTES")).created(2)
        save(listOf(proposed, kept), number = 3)
        save(listOf(claim("새 주장"), kept), number = 4)

        // 사람이 확인한 반증은 먼저 빠졌어도 앞에 온다
        val counted = omitted().map { it["statement"].asString() to it["refutingEvidenceCount"].asInt() }
        assertEquals(listOf("검토한 반박" to 1, "제출한 반박" to 2), counted)
        assertEquals(listOf(2, 3), omitted().map { it["researchRevision"].asInt() })
        assertEquals(listOf(true, false), omitted().map { it["confirmed"].asBoolean() })
        assertEquals(2, research()["research"]["omittedRefutationCount"].asInt())
        assertEquals("${found.subject.claimId}", omitted()[0]["claimId"].asString())
        assertEquals(listOf("검토한 반박"), omitted("?researchRevision=3").map { it["statement"].asString() })
        listOf(1, 2).forEach { assertTrue(omitted("?researchRevision=$it").isEmpty()) }
        assertTrue(omitted(topic = newTopic(port, session, channel).also { save(listOf(claim("다른 주제")), 1, it) }).isEmpty())
    }

    @Test
    fun `confirmed refutations are never pushed out of the list`() {
        val report = read(REPORT)
        fun claim(name: String, relation: EvidenceRelation) =
            Claim(ClaimSubject(UUID.randomUUID(), 1, name, "범위", ClaimType.FACT), listOf(evidence(report, relation = relation)))
        val found = claim("검토한 반박", EvidenceRelation.SUPPORTS)
        save(listOf(found), number = 1)
        review(1, listOf(source(report)), item(0, claim = found.subject.claimId, finding = "REFUTES")).created(2)
        save(List(200) { claim("제출한 반박 $it", EvidenceRelation.REFUTES) }, number = 3)
        save(listOf(claim("새 주장", EvidenceRelation.SUPPORTS)), number = 4)
        assertEquals(200 to 201, omitted().size to research()["research"]["omittedRefutationCount"].asInt())
        assertEquals("검토한 반박", omitted().first()["statement"].asString())
    }

    @Test
    fun `a confirmed refutation is not set aside by an unconfirmed review`() {
        val report = read(REPORT)
        save(evidence(report))
        review(1, listOf(source(report)), item(0, finding = "REFUTES")).created(2)
        listOf(item(0, finding = "UNCHECKED"), item(0, located = false)).forEach {
            assertRefused(review(2, emptyList(), it), "/reviews/0/finding")
        }
        assertReviewed(1)
        review(2, emptyList(), item(0, finding = "CONTEXT")).created(3)
    }

    @Test
    fun `a proposed refutation the reviewer settled is not listed`() {
        val report = read(REPORT)
        fun claim(name: String, vararg evidence: ClaimEvidence) =
            Claim(ClaimSubject(UUID.randomUUID(), 1, name, "범위", ClaimType.FACT), evidence.toList())
        val refuting = evidence(report, relation = EvidenceRelation.REFUTES)
        // 같은 위치를 두 번 인용해도 검토는 하나다
        val refuted = claim("반박을 제출한 주장", refuting, refuting)
        val other = claim("다른 주장")
        save(listOf(refuted, other), number = 1)
        val unconfirmed = item(0, claim = refuted.subject.claimId, finding = "CONTEXT", located = false)
        review(1, listOf(source(report)), unconfirmed).created(2)
        save(listOf(other), number = 3)
        assertEquals(1, omitted().size)

        save(listOf(refuted, other), number = 4)
        review(4, listOf(source(report)), item(0, claim = refuted.subject.claimId, finding = "CONTEXT")).created(5)
        save(listOf(other), number = 6)
        assertTrue(omitted().isEmpty())
        assertEquals(1, omitted("?researchRevision=3").size)
    }

    @Test
    fun `headers and fields are checked`() {
        val target = path(topic)
        val valid = body(1, emptyList(), listOf(item(0)))
        val key = arrayOf("Idempotency-Key", randomKey())
        fun assertInvalid(headers: Array<String>, vararg paths: String, path: String = target, body: String = valid) =
            assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *session.headers, *headers, body = body), *paths)
        assertInvalid(emptyArray(), "Idempotency-Key")
        assertInvalid(key, "topicId", path = target.replace("$topic", "1"))
        val undated = item(0).replace(",\"expiresAt\":null", "")
        assertInvalid(key, "/sources", "/reviews/0/expiresAt", body = """{"researchRevision":1,"reviews":[$undated]}""")
        assertInvalid(key, "", body = valid + " ".repeat(64 * 1024))
        val noCsrf = request(port, "POST", target, "Cookie", session.cookie, *key, body = valid)
        assertEquals(403, noCsrf.statusCode())
        assertReviewed(0)
    }

    private fun answerIn(channel: UUID): UUID {
        val sent = sendMessage(port, session, newConversation(port, session, channel))
        assertEquals(200, sent.statusCode(), sent.body())
        return UUID.fromString(readEvents(sent.body()).last().second!!.at("/message/messageId").asString())
    }

    private fun url(address: String) = checkNotNull(WebUrl.parse(address))

    /** 이 채널의 답변이 [address] 를 읽은 원문 버전. */
    private fun read(address: String, body: String = "합성 원문", provider: PageProvider = PageProvider.HTTP): UUID {
        val page = WebPage(url(address), "text/html", "제목", null, body, truncated = false)
        log.addRead(answer, provider, url(address), PageOutcome.Read(page))
        val latest = "channel_id = ? AND url_hash = ? AND outcome = 'OK' ORDER BY created_at DESC LIMIT 1"
        return jdbc.sql("SELECT version_id FROM web_page_reads WHERE $latest")
            .params(channel, url(address).hash).query(UUID::class.java).single()
    }

    private fun evidence(source: UUID, locator: String = "첫 문단", relation: EvidenceRelation = EvidenceRelation.SUPPORTS) =
        ClaimEvidence(source, locator, relation)

    private fun save(vararg evidence: ClaimEvidence, number: Int = 1, topic: UUID = this.topic) =
        save(listOf(Claim(subject, evidence.toList())), number, topic)

    private fun save(claims: List<Claim>, number: Int, topic: UUID = this.topic) =
        writer.save(ClaimPack(ResearchRevision(channel, topic, number), claims), emptyList())

    private fun source(version: UUID, sameAs: UUID? = null) =
        """{"sourceVersionId":"$version","sameOriginAs":${sameAs?.let { "\"$it\"" }}}"""

    private fun item(
        index: Int,
        finding: String = "DIRECT",
        located: Boolean = true,
        rights: Boolean = true,
        expiresAt: Instant? = null,
        claim: UUID = subject.claimId,
    ) = """{"claimId":"$claim","evidenceIndex":$index,"finding":"$finding","locatorConfirmed":$located,""" +
        """"rightsConfirmed":$rights,"expiresAt":${expiresAt?.let { "\"$it\"" }}}"""

    private fun body(revision: Int, sources: List<String>, reviews: List<String>) =
        """{"researchRevision":$revision,"sources":[${sources.joinToString(",")}],"reviews":[${reviews.joinToString(",")}]}"""

    private fun path(topic: UUID) = "/api/v1/topics/$topic/research-reviews"

    private fun review(
        revision: Int,
        sources: List<String>,
        vararg reviews: String,
        topic: UUID = this.topic,
        session: TestSession = this.session,
        key: String = randomKey(),
    ): HttpResponse<String> = request(
        port, "POST", path(topic), *session.headers, "Idempotency-Key", key, body = body(revision, sources, reviews.toList()),
    )

    private fun HttpResponse<String>.created(revision: Int) =
        assertEquals(revision, json("ResearchReviewed", 201)["researchRevision"].asInt())

    private fun research(query: String = "", topic: UUID = this.topic): JsonNode =
        request(port, "GET", "/api/v1/topics/$topic/research$query", *session.headers).json("TopicResearch")

    private fun JsonNode.claim() = this["research"]["claims"].single()

    private fun omitted(query: String = "", topic: UUID = this.topic) =
        research(query, topic)["research"]["omittedRefutations"].values().toList()

    /** 검토가 바꾸면 안 되는 것. */
    private fun state() = listOf("web_searches", "web_page_reads", "web_page_versions", "conversation_messages", "contents")
        .map { jdbc.count("$it WHERE channel_id = ?", channel) } +
        jdbc.sql("SELECT status FROM topics WHERE id = ?").param(topic).query(String::class.java).single()

    private fun setStatus(status: String) = jdbc.sql("UPDATE topics SET status = ? WHERE id = ?").params(status, topic).update()

    private fun member(role: String): TestUser = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }

    /** [role] 이 비면 채널에서 뺀다. */
    private fun changeRole(user: TestUser, role: String) {
        jdbc.sql("DELETE FROM channel_members WHERE channel_id = ? AND user_id = ?").params(channel, user.id).update()
        if (role.isNotEmpty()) jdbc.addMember(channel, user, role)
    }

    private fun assertRefused(response: HttpResponse<String>, vararg paths: String) =
        assertError(422, "UNPROCESSABLE_REQUEST", response, *paths)

    /** 저장한 검토 회차, 감사, 멱등 기록의 수. */
    private fun assertReviewed(expected: Int) {
        val reviewed = "(SELECT DISTINCT topic_id, research_revision FROM claim_evidence_reviews WHERE channel_id = ?) r"
        assertEquals(expected, jdbc.count(reviewed, channel))
        assertEquals(expected, jdbc.count("audit_log WHERE action = 'RESEARCH_REVIEWED' AND channel_id = ?", channel))
        assertEquals(expected, jdbc.count("idempotent_requests WHERE operation = 'reviewResearch' AND channel_id = ?", channel))
    }
}
