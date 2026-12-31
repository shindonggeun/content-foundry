package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovalDecision.APPROVE
import foundry.domainlayer.content.domain.model.ApprovalDecision.REJECT
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimRef
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.application.service.EvidenceApprovals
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
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.application.port.out.PronunciationDictionaryStore
import foundry.domainlayer.speech.application.service.NarrationPlanService
import foundry.global.error.ApprovalStaleException
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.decideEvidence
import foundry.support.decideScript
import foundry.support.insertDecision
import foundry.support.json
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.setContentState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.getBean
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val REPORT = "https://example.org/report"
private const val OTHER = "https://example.net/other"
private const val QUOTE = "수리선이 케이블을 끌어올려 다시 잇는다."

/** P2-55. 연결 묶음이 있는 대본의 승인은 그 묶음이 고정한 조사 회차의 근거 승인에 묶인다. 원문은 합성 글이고 외부 요청은 없다. */
@PostgresApiTest
class ScriptEvidencePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val approvals: ScriptApprovals,
    private val writer: ClaimPackWriter,
    private val log: SearchLog,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
    settings: ProductionSettingsService,
    passwords: PasswordHasher,
) {
    /** 대본을 승인한 뒤 근거 승인이 무효가 되는 길. */
    enum class End { EXPIRED, REPLACED, RESEARCHED, REJECTED }

    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val channel = newChannel(port, session)
    private val answer = jdbc.answerOf(port, session, channel).messageId
    private val expiry = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS)

    /** 주소가 다른 원문 둘이 지지하는 사실 주장. */
    private val sources = listOf(REPORT, OTHER).associateBy { read(it) }
    private val fact = Claim(
        ClaimSubject(UUID.randomUUID(), 1, "끊어진 해저 케이블은 수리선이 잇는다.", "해저 광케이블", ClaimType.FACT),
        sources.keys.map { ClaimEvidence(it, QUOTE, EvidenceRelation.SUPPORTS) },
    )
    private val links = ClaimEntry(ClaimPlace(ClaimTarget.NARRATION, 1), ClaimRef(fact.subject.claimId, 1))
    private val draft = RevisionDraft("제목", listOf(SceneDraft(5000, "끊어지면 수리선이 잇습니다", "수리선이 잇습니다")))
    private val script = ReviewedScript(beans, actor, channel)

    init {
        settings.get(actor, channel).let { settings.save(actor, channel, it.version, it.values.copy(voiceId = "fake-ko"), "trace") }
        research(1)
        script.edit(draft)
    }

    private val revision: RevisionSummary = script.link(links)

    /** 대본의 승인을 보는 곳 가운데 작업의 수락과 음성 계획. */
    private inner class Judges(val approvals: ScriptApprovals) {
        private val acceptance =
            JobAcceptance(
                beans.getBean<JobStore>(), beans.getBean<InboxStore>(), approvals, beans.getBean<ProductionPauseStore>(),
                "worker", Duration.ofMinutes(1),
            )
        private val plans =
            NarrationPlanService(approvals, beans.getBean<PronunciationDictionaryStore>(), beans.getBean<NarrationTrackStore>(), beans.getBean())

        fun accept(job: Job): AcceptResult? = transactions.execute {
            acceptance.accept(JobCommand(UUID.randomUUID(), job.traceId, channel, job.subjectVersion, job.id, 1, job.type))
        }

        fun plan() = transactions.execute { plans.plan(channel, revision.id) }
    }

    private val now = Judges(approvals)

    /** 조회의 해시를 그대로 되보내면 승인된다. 근거를 승인하기 전에는 반려만 받는다. */
    @Test
    fun `a linked script is approved only while its evidence approval is effective`() {
        val unapproved = seen()
        assertEquals(hash(evidence = null), unapproved)
        assertStale(submit(APPROVE, unapproved))
        submit(REJECT, unapproved).json("Approval", 201)
        assertState(ContentState.SCRIPT_READY)

        val evidence = script.decideEvidence()
        val approvable = seen()
        assertEquals(hash(evidence), approvable)
        assertStale(submit(APPROVE, unapproved))
        val approved = submit(APPROVE, approvable).json("Approval", 201)["approvalId"].asString()
        assertState(ContentState.ASSETS_PENDING)
        assertEquals(approved, "${effective()}")
        // 조회의 유효한 승인도 같은 판정이다
        assertEquals(approved, listed())
        script.decideEvidence(REJECT)
        assertNull(listed())
        assertEquals(unapproved, seen())
    }

    /** P2-56. 화면이 쓸 길 그대로다. 조회가 준 값으로 근거를 승인하고, 다시 조회한 해시로 대본을 승인한다. */
    @Test
    fun `evidence approved over the api opens the linked script`() {
        assertStale(submit(APPROVE, seen()))
        val shown = request(port, "GET", "/api/v1/topics/${script.topic}/research", *session.headers).json("TopicResearch")
        val body = mapOf(
            "decision" to APPROVE, "subjectVersion" to shown["latestRevision"], "subjectHash" to shown["research"]["evidenceSubjectHash"],
            "lastDecisionId" to shown["lastDecision"].takeUnless { it.isNull }?.get("approvalId"),
        )
        val evidence = decideEvidence(port, session, script.topic, Contracts.json.writeValueAsString(body)).json("Approval", 201)
        val approvable = seen()
        assertEquals(hash(UUID.fromString(evidence["approvalId"].asString())), approvable)
        assertEquals(submit(APPROVE, approvable).json("Approval", 201)["approvalId"].asString(), listed())
        assertState(ContentState.ASSETS_PENDING)
    }

    /** 검수할 사람이 조회한 뒤 근거 쪽이 바뀌었다. 반려도 지금의 해시를 본 것만 받는다. */
    @Test
    fun `a decision made before the evidence changed is stale`() {
        script.decideEvidence()
        val before = seen()
        script.decideEvidence(REJECT)
        ApprovalDecision.entries.forEach { assertStale(submit(it, before)) }
        script.decideEvidence()
        ApprovalDecision.entries.forEach { assertStale(submit(it, before)) }
        submit(APPROVE, seen()).json("Approval", 201)
    }

    @Test
    fun `an approval of another research revision does not count`() {
        script.decideEvidence()
        research(2)
        // 연결은 1회차를 고정했고 승인할 수 있는 회차는 2회차다
        val evidence = script.decideEvidence(researchRevision = 2)
        assertEquals(hash(evidence = null), seen())
        assertStale(submit(APPROVE, seen()))
        val linked = script.link(links, researchRevision = 2)
        assertEquals(hash(evidence, linked), seen())
        assertEquals(script.decide(linked), effective())
    }

    @ParameterizedTest
    @EnumSource(End::class)
    fun `an approval ends with its evidence approval`(end: End) {
        script.decideEvidence()
        val approval = script.decide(revision)
        val (running, waiting) = List(2) { script.start(revision, approval) }
        assertEquals(AcceptResult.Accepted::class, now.accept(running)?.let { it::class })
        assertEquals(approval, now.plan()?.scriptApprovalId)

        var later = now
        when (end) {
            End.EXPIRED -> later = Judges(approvalsAt(expiry))
            End.REPLACED -> read(OTHER, "바뀐 안내. $QUOTE")
            End.RESEARCHED -> research(2)
            End.REJECTED -> script.decideEvidence(REJECT)
        }
        assertNull(later.approvals.findEffective(channel, revision.id))
        assertThrows(ApprovalStaleException::class.java) {
            transactions.execute { later.approvals.requireEffective(channel, script.content) }
        }
        assertThrows(ApprovalStaleException::class.java) { later.plan() }
        assertEquals(AcceptResult.Ignored(IgnoreReason.APPROVAL_STALE), later.accept(waiting))
        assertEquals("BLOCKED APPROVAL_STALE 0", row(waiting))
        // 콘텐츠의 상태는 그대로다. 결정은 남는다
        assertState(ContentState.ASSETS_PENDING)
        assertEquals(1, jdbc.count("approvals WHERE kind = 'SCRIPT' AND subject_id = ?", revision.id))
    }

    /** 근거의 ID 를 해시에 넣은 까닭이다. 넣지 않으면 막힌 작업의 승인이 같은 ID 로 되살아나 새 작업을 만들 수 없다. */
    @Test
    fun `approving the same research again does not bring the script approval back`() {
        val evidence = script.decideEvidence()
        val approval = script.decide(revision)
        val job = script.start(revision, approval, input = emptyMap())
        // 유효한 근거 승인을 다시 승인한 것은 새 승인이 아니다
        assertEquals(evidence, script.decideEvidence())
        assertEquals(approval, effective())

        // 근거 승인이 없는 동안은 다시 승인해도 유효하지 않으므로 이유를 알려 주고 받지 않는다. 음성을 고른 채널이라 근거만 막는다
        script.decideEvidence(REJECT)
        val offered = reapproval()
        assertEquals("NO_EFFECTIVE_APPROVAL", offered["reason"].asString())
        assertEquals("연결한 조사 회차에 유효한 근거 승인이 없습니다", offered["problem"].asString())
        assertError(409, "APPROVAL_STALE", again(APPROVE))
        assertState(ContentState.ASSETS_PENDING)

        assertNotEquals(evidence, script.decideEvidence())
        assertNull(effective())
        assertEquals(AcceptResult.Ignored(IgnoreReason.APPROVAL_STALE), now.accept(job))

        // 대본을 고치지 않고 다시 승인한다(P3-36). 유효하지 않게 된 승인도 본 마지막 결정이다(P3-51)
        assertTrue(reapproval()["problem"].isNull)
        assertError(409, "APPROVAL_STALE", again(APPROVE, "lastDecisionId" to null))
        val renewed = UUID.fromString(again(APPROVE, "lastDecisionId" to approval).json("Approval", 201)["approvalId"].asString())
        assertEquals(renewed, effective())
        assertTrue(reapproval().isNull)
        val next = script.start(revision, renewed, input = emptyMap())
        assertEquals(AcceptResult.Accepted::class, now.accept(next)?.let { it::class })
        assertEquals("BLOCKED APPROVAL_STALE 0", row(job))
    }

    /** 근거 승인 없이도 검수를 지난 대본을 반려해 SCRIPT_READY 로 돌릴 수 있다. */
    @Test
    fun `a reviewed script whose evidence approval ended can be sent back`() {
        script.decideEvidence()
        script.decide(revision)
        script.decideEvidence(REJECT)
        again(REJECT).json("Approval", 201)
        assertState(ContentState.SCRIPT_READY)
    }

    /** 근거 승인을 보지 않고 적은 승인은 뒤에 근거를 승인해도 유효해지지 않는다. */
    @Test
    fun `an approval recorded without evidence never becomes effective`() {
        jdbc.insertDecision(channel, revision.id, 1, hash(evidence = null), no = 1, "APPROVE", owner.id)
        assertNull(effective())
        ApprovalDecision.entries.forEach {
            script.decideEvidence(it)
            assertNull(effective())
        }
    }

    /** 연결이 없는 대본의 승인은 v1 이고 조사와 관계없다. */
    @Test
    fun `a script without links does not look at the evidence`() {
        val plain = ReviewedScript(beans, actor, channel)
        val saved = plain.edit()
        plain.research(1)
        val approval = plain.decide(saved)
        val v1 = stableHash("approval-script-v1", "revisionId", "${saved.id}", "contentHash", saved.contentHash)
        assertEquals(1, jdbc.count("approvals WHERE id = ? AND subject_hash = ?", approval, v1))
        ApprovalDecision.entries.forEach {
            plain.decideEvidence(it)
            assertEquals(approval, approvals.findEffective(channel, saved.id)?.id)
        }
        assertEquals(AcceptResult.Accepted::class, now.accept(plain.start(saved, approval))?.let { it::class })
    }

    /** 결정이 근거를 읽은 뒤 커밋하기 전에 반려가 커밋됐다. 승인은 남지만 유효하지 않다. */
    @Test
    fun `evidence rejected during the decision leaves an approval that is not effective`() {
        script.decideEvidence()
        jdbc.setContentState(script.content, ContentState.AWAITING_SCRIPT_REVIEW)
        val reviewed = NewScriptDecision(APPROVE, revision.revisionNo, approvals.subject(channel, revision).hash)
        lateinit var approval: UUID
        approvals.decide(actor, revision.id, reviewed, IdempotentRequest("approveScript", randomKey(), hash(null)), "trace") {
            CompletableFuture.runAsync { script.decideEvidence(REJECT) }.get(10, TimeUnit.SECONDS)
            approval = it.id
            StoredResponse(201, "{}")
        }
        assertEquals(1, jdbc.count("approvals WHERE id = ? AND decision = 'APPROVE'", approval))
        assertState(ContentState.ASSETS_PENDING)
        assertNull(effective())
        assertEquals(AcceptResult.Ignored(IgnoreReason.APPROVAL_STALE), now.accept(script.start(revision, approval)))
    }

    /** 콘텐츠만 잠그므로 근거의 반려는 기다리지 않고 끼어든다. 그 사이 만든 작업은 수락할 때 막힌다. */
    @Test
    fun `evidence can be rejected while a job is being made`() {
        script.decideEvidence()
        val approval = script.decide(revision)
        val job = checkNotNull(
            transactions.execute {
                assertEquals(approval, approvals.requireEffective(channel, script.content).id)
                CompletableFuture.runAsync { script.decideEvidence(REJECT) }.get(10, TimeUnit.SECONDS)
                script.start(revision, approval)
            },
        )
        assertEquals(AcceptResult.Ignored(IgnoreReason.APPROVAL_STALE), now.accept(job))
    }

    /** [address] 를 읽은 원문 버전. */
    private fun read(address: String, body: String = "해저 케이블 안내. $QUOTE"): UUID {
        val url = checkNotNull(WebUrl.parse(address))
        log.addRead(answer, PageProvider.HTTP, url, PageOutcome.Read(WebPage(url, "text/html", "제목", null, body, truncated = false)))
        val latest = "channel_id = ? AND url_hash = ? AND outcome = 'OK' ORDER BY created_at DESC LIMIT 1"
        return jdbc.sql("SELECT version_id FROM web_page_reads WHERE $latest").params(channel, url.hash).query(UUID::class.java).single()
    }

    /** 지지하는 근거를 모두 검토한 회차. 검토는 [expiry] 에 끝난다. */
    private fun research(number: Int) {
        val research = ResearchRevision(channel, script.topic, number)
        val reviews = fact.evidence.map {
            val url = checkNotNull(WebUrl.parse(sources.getValue(it.sourceVersionId)))
            SourceReview(
                research, EvidenceKey(fact.subject, it.sourceVersionId, it.locator),
                SourceVersion(PageProvider.HTTP, url, originId = it.sourceVersionId, superseded = false),
                locatorConfirmed = true, rightsConfirmed = true, expiry, EvidenceFinding.DIRECT,
            )
        }
        writer.save(ClaimPack(research, listOf(fact)), reviews)
    }

    /** 시계만 [at] 인 판정. 나머지는 앱의 빈이다. */
    private fun approvalsAt(at: Instant): ScriptApprovals {
        val evidence = EvidenceApprovals(
            beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(),
            beans.getBean(), Clock.fixed(at, ZoneOffset.UTC),
        )
        return ScriptApprovals(
            beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), evidence,
        )
    }

    /** 승인 해시의 규칙. 운영 코드로 계산하지 않는다. */
    private fun hash(evidence: UUID?, of: RevisionSummary = revision): String {
        val claims = checkNotNull(of.claims)
        val approved = evidence?.let { listOf("evidenceApprovalId", "$it") }.orEmpty()
        return stableHash(
            "approval-script-v3", "revisionId", "${of.id}", "contentHash", of.contentHash, "claimSetNo", "${claims.setNo}",
            "claimLinksHash", claims.linksHash, *approved.toTypedArray(),
        )
    }

    /** 검수할 사람이 조회에서 받는 해시. */
    private fun seen(): String =
        request(port, "GET", "/api/v1/contents/${script.content}/revisions/1", *session.headers).json("Revision")["scriptSubjectHash"].asString()

    private fun history(): JsonNode =
        request(port, "GET", "/api/v1/revisions/${revision.id}/script-approvals", *session.headers).json("ScriptApprovalHistory")

    /** 조회가 답하는 유효한 승인. */
    private fun listed(): String? = history()["effectiveApprovalId"].takeUnless { it.isNull }?.asString()

    private fun reapproval(): JsonNode = history()["reapproval"]

    /** 검수를 요청한 상태로 바꾸고 API 로 결정을 보낸다. */
    private fun submit(decision: ApprovalDecision, hash: String): HttpResponse<String> {
        jdbc.setContentState(script.content, ContentState.AWAITING_SCRIPT_REVIEW)
        return send(mapOf("decision" to decision, "subjectVersion" to 1, "subjectHash" to hash))
    }

    /** 상태를 바꾸지 않고, 검수를 지난 대본을 조회한 대로 다시 결정한다. */
    private fun again(decision: ApprovalDecision, vararg more: Pair<String, Any?>): HttpResponse<String> = send(
        mapOf(
            "decision" to decision, "subjectVersion" to 1, "subjectHash" to seen(),
            "productionSettingsVersion" to reapproval()["productionSettingsVersion"].asInt(),
        ) + more,
    )

    private fun send(body: Map<String, Any?>) = decideScript(port, session, revision.id, Contracts.json.writeValueAsString(body))

    private fun assertStale(response: HttpResponse<String>) {
        assertError(409, "APPROVAL_STALE", response)
        assertState(ContentState.AWAITING_SCRIPT_REVIEW)
    }

    private fun assertState(state: ContentState) =
        assertEquals(1, jdbc.count("contents WHERE id = ? AND state = ?", script.content, state.name))

    private fun effective(): UUID? = approvals.findEffective(channel, revision.id)?.id

    /** 작업의 상태, 이유, 시도의 수. */
    private fun row(job: Job): String = jdbc.sql(
        "SELECT concat_ws(' ', status, last_error_code, (SELECT count(*) FROM job_attempts a WHERE a.job_id = j.id)) FROM jobs j WHERE id = ?",
    ).param(job.id).query(String::class.java).single()
}
