package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.ArchiveStore
import foundry.domainlayer.content.application.service.EvidenceDecisions
import foundry.domainlayer.content.application.service.answerOf
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovalDecision.APPROVE
import foundry.domainlayer.content.domain.model.ApprovalDecision.REJECT
import foundry.domainlayer.content.domain.model.RevisionSource
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimContent
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.DraftClaim
import foundry.domainlayer.discovery.domain.model.DraftEvidence
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.NewReview
import foundry.domainlayer.discovery.domain.model.OriginStatement
import foundry.domainlayer.discovery.domain.model.ResearchDraft
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.evidenceSubjectHash
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ApprovalStaleException
import foundry.global.error.IdempotencyConflictException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.concurrently
import foundry.support.count
import foundry.support.newChannel
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.whileFailing
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.getBean
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val REPORT = "https://example.org/report"
private const val OTHER = "https://example.net/other"
private const val COPY = "https://example.com/copy"
private const val BODY = "해저 케이블 안내. 수리선이 케이블을 끌어올려 다시 잇는다."
private const val CHANGED = "바뀐 안내. 수리선이 케이블을 끌어올려 다시 잇는다."
private const val QUOTE = "수리선이 케이블을 끌어올려 다시 잇는다."

/** P2-53~54. 조사 회차의 근거 승인과 유효 판정. 원문은 합성 글이고 외부 요청은 없다. V35 의 제약은 EvidenceDecisionPostgresTest 가 본다. */
@PostgresApiTest
class EvidenceApprovalPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val approvals: EvidenceApprovals,
    private val decisions: EvidenceDecisions,
    private val queries: TopicResearchService,
    private val sealed: SealedResearchReader,
    private val reviewing: ResearchReviewService,
    private val recorder: ResearchRecorder,
    private val writer: ClaimPackWriter,
    private val log: SearchLog,
    private val archives: ArchiveStore,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
) {
    /** 승인한 뒤에 생기는 변화. */
    enum class Change { REVIEWED, ANSWERED, REPLACED, REJECTED }

    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var actor: Actor
    private lateinit var channel: UUID
    private lateinit var topic: UUID
    private lateinit var answer: RevisionSource
    private lateinit var fact: Claim

    /** 원천이 다른 원문 둘이 지지하는 사실 주장. 첫 회차에 저장하고 둘째 회차에서 검토했다. */
    @BeforeEach
    fun createApprovableResearch() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        actor = owner.actor()
        channel = newChannel(port, session)
        topic = newTopic(port, session, channel)
        answer = jdbc.answerOf(port, session, channel)
        fact = claim("끊어진 해저 케이블은 수리선이 잇는다.", evidence(read(REPORT)), evidence(read(OTHER)))
        save(1, fact)
        assertEquals(2, review(1, item(0), item(1)))
    }

    @ParameterizedTest
    @EnumSource(ApprovalDecision::class)
    fun `a decision is recorded and changes nothing else`(decision: ApprovalDecision) {
        val before = state()
        val id = decide(decision, notes = "표를 확인했다")
        val expected = listOf("EVIDENCE", "$topic", "2", hash(2), "$decision", "표를 확인했다", "${owner.id}", "trace")
        val row = "SELECT concat_ws('|', kind, topic_id, subject_version, subject_hash, decision, notes, actor_id, trace_id) " +
            "FROM approvals WHERE id = ?"
        assertEquals(expected.joinToString("|"), jdbc.sql(row).param(id).query(String::class.java).single())
        assertEquals(id.takeIf { decision == APPROVE }, effective())
        // 대본이 고정한 회차가 최근 회차가 아니면 승인하지 않은 회차다
        listOf(1, 3).forEach { assertNull(effective(it)) }

        val action = if (decision == APPROVE) "EVIDENCE_APPROVED" else "EVIDENCE_REJECTED"
        val details = """{"approvalId": "$id", "researchRevision": "2", "omittedRefutationCount": "0"}"""
        val audited = "audit_log WHERE action = ? AND entity_id = ? AND actor_id = ? AND entity_type = 'TOPIC' AND safe_details = ?::jsonb"
        assertEquals(1, jdbc.count(audited, action, topic, owner.id, details))
        assertRecorded(1)
        assertEquals(before, state())
    }

    /** 사람이 조회에서 본 값으로 계산한 해시를 승인이 받는다. */
    @Test
    fun `the query and the approval read the same research`() {
        val (report, other) = fact.evidence.map { it.sourceVersionId }
        val refuted = claim("수리는 하루면 끝난다.", evidence(other, EvidenceRelation.REFUTES))
        save(3, refuted, fact)
        val opinion = claim("수리선은 멋지다.", ClaimEvidence(report, "제목", EvidenceRelation.CONTEXT, REPORT), type = ClaimType.OPINION)
        save(4, opinion, fact)
        val expiry = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS).plusNanos(999)
        review(4, item(0), item(1, expiresAt = expiry), item(0, claim = opinion, finding = EvidenceFinding.CONTEXT))

        val shown = checkNotNull(queries.get(actor, topic, revisionNo = null).research)
        val evidence = shown.claims.flatMap { it.evidence }
        assertEquals(listOf(5, 3, 1), listOf(shown.researchRevision, evidence.mapNotNull { it.review }.size, shown.omittedRefutations.total))
        val pack = ClaimPack(
            ResearchRevision(channel, topic, shown.researchRevision), shown.claims.map { Claim(it.subject, it.evidence.map { e -> e.item }) },
        )
        val id = decide(number = 5, hash = pack.evidenceSubjectHash(evidence.mapNotNull { it.review }, shown.omittedRefutations))
        assertEquals(id, effective(5))
        val audited = "audit_log WHERE entity_id = ? AND safe_details ->> 'omittedRefutationCount' = '1'"
        assertEquals(1, jdbc.count(audited, topic))
    }

    @Test
    fun `a decision names the research the reviewer saw`() {
        val latest = hash(2)
        val unresearched = newTopic(port, session, channel)
        ApprovalDecision.entries.forEach { decision ->
            assertThrows(ApprovalStaleException::class.java) { decide(decision, number = 1) }
            assertThrows(ApprovalStaleException::class.java) { decide(decision, number = 3, hash = latest) }
            assertThrows(ApprovalStaleException::class.java) { decide(decision, hash = stableHash("다른 내용")) }
            assertThrows(ApprovalStaleException::class.java) { decide(decision, number = 1, hash = latest, topic = unresearched) }
        }
        assertThrows(IllegalTransactionStateException::class.java) {
            decisions.append(channel, topic, 2, latest, APPROVE, null, owner.id, "trace")
        }
        assertRecorded(0)
    }

    @Test
    fun `research that cannot be approved is refused where it is but can be rejected`() {
        val source = fact.evidence[0].sourceVersionId
        save(3, fact, claim("근거가 없는 주장"))
        // 이어진 검토가 없는 주장도 함께 막힌다
        assertRefused("claims/0", "claims/1") { decide(number = 3) }
        // 뺀 주장의 반박이 200개를 넘으면 사람이 다 볼 수 없다
        save(4, *Array(200) { claim("반박이 있는 주장 $it", evidence(source, EvidenceRelation.REFUTES)) })
        save(5, claim("반박이 있는 주장", evidence(source, EvidenceRelation.REFUTES)))
        save(6, claim("의견", type = ClaimType.OPINION))
        val omitted = checkNotNull(queries.get(actor, topic, 6).research).omittedRefutations
        assertEquals(200 to 201, omitted.claims.size to omitted.total)
        assertRefused("omittedRefutations") { decide(number = 6) }
        assertRecorded(0)
        decide(REJECT, number = 6)
        assertRecorded(1)
    }

    @Test
    fun `the same key decides once`() {
        val key = randomKey()
        val id = concurrently(4) { decide(key = key) }.toSet().single()
        assertRecorded(1)
        decide(REJECT)
        // 뒤에 반려했어도 처음의 응답이다
        assertEquals(id, decide(key = key))
        assertThrows(IdempotencyConflictException::class.java) { decide(REJECT, key = key) }
        assertRecorded(2)
    }

    /** 반려하기 전에 연 화면은 반려를 모른 채 승인을 보낸다. 유효한 승인이 있으면 무엇을 봤든 덮을 것이 없다. */
    @Test
    fun `an effective approval is not written again and an unseen rejection is not covered`() {
        val id = concurrently(4) { decide() }.toSet().single()
        assertEquals(id, decide(last = null, notes = "다시 승인"))
        assertRecorded(1)
        val rejected = List(2) { decide(REJECT, last = null) }
        listOf(null, id, rejected[0]).forEach { seen -> assertThrows(ApprovalStaleException::class.java) { decide(last = seen) } }
        assertNull(effective())
        assertRecorded(3)
        val renewed = decide(last = rejected[1])
        assertEquals(4, (rejected + id + renewed).toSet().size)
        assertEquals(renewed, effective())
        assertRecorded(4)
    }

    @Test
    fun `reviewers decide on open topics of active channels`() {
        val stranger = jdbc.addUser(passwords, admin = true).actor()
        val hash = hash(2)
        listOf(topic, UUID.randomUUID()).forEach {
            assertThrows(ResourceNotFoundException::class.java) { decide(actor = stranger, topic = it, hash = hash) }
        }
        listOf("VIEWER", "EDITOR").forEach {
            assertThrows(ActionNotAllowedException::class.java) { decide(actor = member(it).actor()) }
        }
        val archive = "UPDATE channels SET archived_at = %s WHERE id = '$channel'"
        jdbc.sql(archive.format("now()")).update()
        val failure = assertThrows(RuntimeException::class.java) { decide() }
        assertTrue(archives.isArchivedWrite(failure), "$failure")
        jdbc.sql(archive.format("NULL")).update()
        listOf("HOLD", "REJECTED").forEach {
            setStatus(it)
            assertRefused("topicId") { decide() }
        }
        assertRecorded(0)
        // 반려는 승인을 거두는 길이라 막지 않는다
        decide(REJECT)
        setStatus("RESEARCHING")
        val reviewer = member("REVIEWER").actor()
        assertEquals(decide(actor = reviewer), effective())
        assertRecorded(2)
    }

    /** 첫 요청은 주제를, 같은 키의 둘째 요청은 첫 요청을 기다린다. 둘 다 권한을 확인한 뒤에 멈춘다. */
    @ParameterizedTest
    @ValueSource(strings = ["EDITOR", ""])
    fun `role lost while waiting decides nothing`(role: String) {
        val reviewer = member("REVIEWER")
        val hash = hash(2)
        val key = randomKey()
        val results = jdbc.whileLocked(topic, "topics") { waiting ->
            val sent = List(2) { sending { decide(actor = reviewer.actor(), hash = hash, key = key) } }
            waiting(2)
            jdbc.sql("DELETE FROM channel_members WHERE channel_id = ? AND user_id = ?").params(channel, reviewer.id).update()
            if (role.isNotEmpty()) jdbc.addMember(channel, reviewer, role)
            sent
        }.map { it.get(20, TimeUnit.SECONDS).exceptionOrNull() }
        val refusal = if (role.isEmpty()) ResourceNotFoundException::class.java else ActionNotAllowedException::class.java
        results.forEach { assertInstanceOf(refusal, it) }
        assertRecorded(0)
    }

    @ParameterizedTest
    @ValueSource(strings = ["approvals", "audit_log", "idempotent_requests"])
    fun `failure of any write leaves nothing`(table: String) {
        val key = randomKey()
        val event = if (table == "idempotent_requests") "UPDATE" else "INSERT"
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertThrows(DataAccessException::class.java) { decide(key = key) }
        }
        assertRecorded(0)
        assertEquals(0, jdbc.count("idempotent_requests WHERE operation = 'approveEvidence' AND channel_id = ?", channel))
        assertEquals(decide(key = key), effective())
        assertRecorded(1)
    }

    /** 둘 다 주제의 잠금을 기다린다. 먼저 줄을 선 쪽부터 저장한다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an approval and new research at once leave no approval of outdated research`(approvalFirst: Boolean) {
        val hash = hash(2)
        val approve = { sending { decide(hash = hash) } }
        val renew = { sending { review(2, item(0)) } }
        val (approved, renewed) = jdbc.whileLocked(topic, "topics") { waiting ->
            val first = (if (approvalFirst) approve else renew)().also { waiting(1) }
            val second = (if (approvalFirst) renew else approve)().also { waiting(2) }
            if (approvalFirst) first to second else second to first
        }.toList().map { it.get(20, TimeUnit.SECONDS) }
        assertEquals(3, renewed.getOrThrow())
        if (approvalFirst) approved.getOrThrow()
        else assertInstanceOf(ApprovalStaleException::class.java, approved.exceptionOrNull())
        assertRecorded(if (approvalFirst) 1 else 0)
        listOf(2, 3).forEach { assertNull(effective(it)) }
        assertEquals(decide(number = 3), effective(3))
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `an approval ends when the research changes`(change: Change) {
        assertEquals(decide(), effective())
        when (change) {
            Change.REVIEWED -> review(2, item(0))
            // 같은 주장과 근거를 다시 저장해 검토가 모두 이어졌다
            Change.ANSWERED -> {
                val evidence = listOf(REPORT, OTHER).map { DraftEvidence(it, QUOTE, EvidenceRelation.SUPPORTS) }
                val claim = DraftClaim(fact.subject.run { ClaimContent(statement, scope, type) }, evidence)
                val scope = ReadScope(answer.conversationId, seqs = 1..2)
                transactions.executeWithoutResult { recorder.record(channel, topic, ResearchDraft(listOf(claim)), scope) }
            }
            // 지지하는 원문 둘 중 하나만 바뀌었다
            Change.REPLACED -> read(OTHER, CHANGED)
            Change.REJECTED -> decide(REJECT)
        }
        listOf(2, 3).forEach { assertNull(effective(it)) }
        assertRecorded(if (change == Change.REJECTED) 2 else 1)
        if (change == Change.REPLACED) return assertRefused("claims/0") { decide() }
        val latest = if (change == Change.REJECTED) 2 else 3
        assertEquals(decide(number = latest), effective(latest))
    }

    @Test
    fun `an approval ends when a review expires`() {
        val expiry = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS)
        review(2, item(1, expiresAt = expiry))
        val id = decide(number = 3)
        val seen = listOf(expiry.minusNanos(1000), expiry, expiry.plus(30, ChronoUnit.DAYS)).map { now ->
            effective(3, approvals(clock = Clock.fixed(now, ZoneOffset.UTC)))
        }
        assertEquals(listOf(id, null, null), seen)
    }

    @Test
    fun `an approval does not come back with the page`() {
        val id = decide()
        read(REPORT)
        log.addRead(answer.messageId, PageProvider.HTTP, url(REPORT), PageOutcome.Failed(ToolFailure.TIMEOUT))
        read(COPY)
        assertEquals(id, effective())

        read(REPORT, CHANGED)
        assertNull(effective())
        assertRefused("claims/0") { decide() }
        read(REPORT)
        assertNull(effective())
        val renewed = decide()
        assertNotEquals(id, renewed)
        assertEquals(renewed, effective())
        assertRecorded(2)
    }

    /** 사실이 아닌 주장의 근거는 교체돼 있어도 승인할 수 있다. 그 승인도 결정한 뒤의 변화로만 끝난다. */
    @Test
    fun `a page replaced before the approval does not end it`() {
        val opinion = claim("수리선은 멋지다.", evidence(read(COPY)), type = ClaimType.OPINION)
        save(3, opinion)
        review(3, item(0, claim = opinion))
        read(COPY, CHANGED)
        val id = decide(number = 4)
        assertEquals(id, effective(4))
        read(COPY, "$CHANGED 또 바뀌었다.")
        assertNull(effective(4))
        assertNotEquals(id, decide(number = 4))
    }

    /** 검토하지 않은 인용은 판정에 쓰지 않으므로 보지 않는다. 사실 주장은 그런 인용이 하나라도 있으면 승인할 수 없다. */
    @Test
    fun `a citation nobody reviewed does not end the approval`() {
        save(3, claim("수리선은 멋지다.", evidence(read(COPY)), type = ClaimType.OPINION))
        val id = decide(number = 3)
        read(COPY, CHANGED)
        assertEquals(id, effective(3))
        assertEquals(id, decide(number = 3))
    }

    /** 승인하기 전에 저장했지만 승인한 뒤에 커밋된 읽기. 승인할 때는 보이지 않는다. */
    @Test
    fun `a read committed after the approval ends it for good`() {
        val commit = beginRead(CHANGED, stored = true)
        assertEquals(decide(), effective())
        commit()
        assertNull(effective())
        // 조회하는 사이에 본문이 돌아왔다
        assertNull(effective(service = approvals(pagesThen { read(REPORT) })))
        assertNull(effective())
        assertEquals(decide(), effective())
    }

    /** 승인할 수 있는지 볼 때는 보이지 않던 읽기다. 결정보다 앞선 시각이라 바뀐 버전 하나만 읽은 것으로 보인다. */
    @Test
    fun `a read committed between the check and the approval refuses it`() {
        val service = approvals(pagesThen(beginRead(CHANGED, stored = true)))
        assertThrows(ApprovalStaleException::class.java) { transactions.execute { decide(service = service) } }
        assertRecorded(0)
        assertRefused("claims/0") { decide() }
    }

    /** 트랜잭션은 승인보다 먼저 시작했지만 읽기는 뒤에 저장했다. 시작한 시각으로 적으면 뒤의 읽기가 승인을 되살린다. */
    @Test
    fun `reads that began before the approval do not bring it back`() {
        val (change, restore) = listOf(CHANGED, BODY).map { beginRead(it, stored = false) }
        assertEquals(decide(), effective())
        change()
        assertNull(effective())
        restore()
        assertNull(effective())
    }

    /** 결정의 시각은 기다리기 시작한 때라, 저장해도 바로 무효인 승인이 된다. */
    @Test
    fun `a page that changed while the approval waited is reviewed again`() {
        val key = randomKey()
        val sent = jdbc.whileLocked(topic, "topics") { waiting ->
            sending { decide(key = key) }.also {
                waiting(1)
                read(REPORT, CHANGED)
                read(REPORT)
            }
        }
        assertInstanceOf(ApprovalStaleException::class.java, sent.get(20, TimeUnit.SECONDS).exceptionOrNull())
        assertRecorded(0)
        assertEquals(decide(key = key), effective())
    }

    private fun url(address: String) = checkNotNull(WebUrl.parse(address))

    /** 이 채널의 답변이 [address] 를 읽은 원문 버전. */
    private fun read(address: String, body: String = BODY): UUID {
        val page = WebPage(url(address), "text/html", "제목", null, body, truncated = false)
        log.addRead(answer.messageId, PageProvider.HTTP, url(address), PageOutcome.Read(page))
        val latest = "channel_id = ? AND url_hash = ? AND outcome = 'OK' ORDER BY created_at DESC LIMIT 1"
        return jdbc.sql("SELECT version_id FROM web_page_reads WHERE $latest")
            .params(channel, url(address).hash).query(UUID::class.java).single()
    }

    /** [REPORT] 를 읽는 트랜잭션을 시작한다. [stored] 면 [body] 를 저장해 두고 부르면 커밋한다. 아니면 부를 때 저장한다. */
    private fun beginRead(body: String, stored: Boolean): () -> Unit {
        val began = CountDownLatch(1)
        val go = CountDownLatch(1)
        val reading = CompletableFuture.runAsync {
            transactions.executeWithoutResult {
                if (stored) read(REPORT, body) else jdbc.sql("SELECT 1").query().singleRow()
                began.countDown()
                check(go.await(20, TimeUnit.SECONDS))
                if (!stored) read(REPORT, body)
            }
        }
        check(began.await(20, TimeUnit.SECONDS))
        return {
            go.countDown()
            reading.get(20, TimeUnit.SECONDS)
        }
    }

    /** 버전을 처음 찾은 직후에 [action] 을 한 번 부른다. */
    private fun pagesThen(action: () -> Unit): ReadPages {
        val pages = beans.getBean<ReadPages>()
        var pending: (() -> Unit)? = action
        fun <T> T.then(): T = also { pending.also { pending = null }?.invoke() }
        return object : ReadPages by pages {
            override fun findCurrent(channelId: UUID, urls: Set<WebUrl>) = pages.findCurrent(channelId, urls).then()
            override fun findSeenSince(channelId: UUID, urls: Set<WebUrl>, since: Instant) =
                pages.findSeenSince(channelId, urls, since).then()
        }
    }

    /** 스프링이 만든 것과 달리 트랜잭션을 열지 않는다. */
    private fun approvals(pages: ReadPages = beans.getBean(), clock: Clock = Clock.systemUTC()) = EvidenceApprovals(
        beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), sealed, decisions, pages, beans.getBean(), clock,
    )

    private fun claim(statement: String, vararg evidence: ClaimEvidence, type: ClaimType = ClaimType.FACT) =
        Claim(ClaimSubject(UUID.randomUUID(), 1, statement, "해저 광케이블", type), evidence.toList())

    private fun evidence(source: UUID, relation: EvidenceRelation = EvidenceRelation.SUPPORTS) = ClaimEvidence(source, QUOTE, relation)

    /** 검토가 없는 회차. */
    private fun save(number: Int, vararg claims: Claim) =
        writer.save(ClaimPack(ResearchRevision(channel, topic, number), claims.toList()), emptyList())

    private fun item(
        index: Int, claim: Claim = fact, finding: EvidenceFinding = EvidenceFinding.DIRECT, expiresAt: Instant? = null,
    ) = NewReview(claim.subject.claimId, index, finding, locatorConfirmed = true, rightsConfirmed = true, expiresAt)

    /** [number] 회차를 검토해 만든 새 회차의 번호. 인용한 원문은 모두 따로 된 원자료다. */
    private fun review(number: Int, vararg reviews: NewReview): Int {
        val pack = checkNotNull(sealed.find(ResearchRevision(channel, topic, number))).pack
        val sources = pack.claims.flatMap { it.evidence }.map { it.sourceVersionId }.distinct().map { OriginStatement(it, null) }
        val request = IdempotentRequest("reviewResearch", randomKey(), stableHash("test"))
        return reviewing.save(actor, topic, ResearchReview(number, sources, reviews.toList()), request, "trace") {
            StoredResponse(201, "${it.researchRevision}")
        }.body.toInt()
    }

    private fun hash(number: Int): String = checkNotNull(sealed.find(ResearchRevision(channel, topic, number))).subjectHash

    /** [number] 회차를 본 결정의 ID. [hash] 와 [last] 를 주지 않으면 그 회차의 지금 해시와 지금의 마지막 결정을 보낸다. */
    private fun decide(
        decision: ApprovalDecision = APPROVE, number: Int = 2, hash: String = hash(number), notes: String? = null,
        key: String = randomKey(), actor: Actor = this.actor, topic: UUID = this.topic,
        last: UUID? = decisions.findLatest(channel, topic)?.id, service: EvidenceApprovals = approvals,
    ): UUID {
        val request = IdempotentRequest("approveEvidence", key, stableHash("$decision", "$number", hash))
        val reviewed = NewEvidenceDecision(decision, number, hash, last, notes)
        val response = service.decide(actor, topic, reviewed, request, "trace") { StoredResponse(201, "${it.id}") }
        return UUID.fromString(response.body)
    }

    private fun effective(number: Int = 2, service: EvidenceApprovals = approvals): UUID? =
        service.findEffective(channel, topic, number)?.id

    /** 다른 연결에서 실행한다. */
    private fun <T> sending(action: () -> T): CompletableFuture<Result<T>> = CompletableFuture.supplyAsync { runCatching(action) }

    private fun assertRefused(vararg names: String, action: () -> Unit) =
        assertEquals(names.toSet(), assertThrows(UnprocessableRequestException::class.java) { action() }.reasons.keys)

    /** 저장한 결정과 감사 기록의 수. */
    private fun assertRecorded(expected: Int) {
        assertEquals(expected, jdbc.count("approvals WHERE kind = 'EVIDENCE' AND channel_id = ?", channel))
        assertEquals(expected, jdbc.count("audit_log WHERE action LIKE 'EVIDENCE\\_%' AND channel_id = ?", channel))
    }

    /** 결정이 바꾸면 안 되는 것. */
    private fun state() = listOf("jobs", "outbox_events", "contents", "claim_pack_seals", "claim_evidence_reviews", "web_page_reads")
        .map { jdbc.count("$it WHERE channel_id = ?", channel) } +
        jdbc.sql("SELECT status FROM topics WHERE id = ?").param(topic).query(String::class.java).single()

    private fun setStatus(status: String) = jdbc.sql("UPDATE topics SET status = ? WHERE id = ?").params(status, topic).update()

    private fun member(role: String): TestUser = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }

    private fun TestUser.actor() = Actor(id, loginId, admin = false)
}
