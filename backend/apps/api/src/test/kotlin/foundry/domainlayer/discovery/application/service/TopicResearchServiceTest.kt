package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.MfaStatus
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.application.port.out.EvidenceDecisionStore
import foundry.domainlayer.content.application.service.EvidenceDecisions
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.EvidenceDecision
import foundry.domainlayer.discovery.adapter.`in`.web.TopicResearchController
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.SourcePage
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.OmittedRefutation
import foundry.domainlayer.discovery.domain.model.OmittedRefutations
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.SourceVersion
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.domainlayer.topic.domain.model.NewTopic
import foundry.domainlayer.topic.domain.model.Topic
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.error.ResourceNotFoundException
import foundry.global.idempotency.IdempotencyStore
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import foundry.global.web.InvalidRequestException
import foundry.support.Contracts
import foundry.support.FakeAuditStore
import foundry.support.channelAccess
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

private const val SAVED_URL = "https://example.org/report"

/** DB 없이 회차 고르기와 조회 시각의 판정을 본다. SQL 은 [TopicResearchPostgresTest] 가 본다. */
class TopicResearchServiceTest {
    private val now = Instant.parse("2026-12-30T00:00:00Z")
    private val member = Actor(UUID.randomUUID(), "member", admin = false)
    private val topic = Topic(UUID.randomUUID(), UUID.randomUUID(), "통신", null, TopicStatus.RESEARCHING, now)
    private val subject = ClaimSubject(UUID.randomUUID(), 2, "해저 케이블을 수리한다.", "선박", ClaimType.FACT)
    private val source = UUID.randomUUID()

    private val packs = mutableMapOf<ResearchRevision, ClaimPack>()
    private val reviews = mutableListOf<SourceReview>()
    private var provider = PageProvider.HTTP
    private val omitted = mutableListOf<OmittedRefutation>()

    private val topics = object : TopicStore {
        override fun findByMember(topicId: UUID, userId: UUID) =
            topic.takeIf { topicId == it.id && userId == member.userId }

        override fun insert(id: UUID, channelId: UUID, topic: NewTopic, status: TopicStatus) = error("쓰지 않는다")
        override fun lock(channelId: UUID, topicId: UUID) = error("쓰지 않는다")
        override fun rejectUnused(topicId: UUID) = error("쓰지 않는다")
    }

    private val research = object : ResearchReader {
        override fun latestRevision(channelId: UUID, topicId: UUID) = packs.keys
            .filter { it.channelId == channelId && it.topicId == topicId }.maxOfOrNull { it.researchRevision }

        override fun findPages(revision: ResearchRevision) = packs.getValue(revision).claims.flatMap { it.evidence }
            .associate { it.sourceVersionId to SourcePage(SAVED_URL, provider, versionNo = 3, fetchedAt = now) }

        override fun findOmittedRefutations(revision: ResearchRevision, limit: Int) =
            omitted.filter { it.researchRevision < revision.researchRevision }.let { OmittedRefutations(it.size, it.take(limit)) }
    }

    private var last: EvidenceDecision? = null
    private val decisions = EvidenceDecisions(object : EvidenceDecisionStore {
        override fun findLatest(channelId: UUID, topicId: UUID) = last
        override fun append(
            channelId: UUID, topicId: UUID, researchRevision: Int, subjectHash: String, decision: ApprovalDecision, notes: String?,
            actorId: UUID, traceId: String,
        ) = error("쓰지 않는다")
    })

    /** 이 채널이 지금 읽은 [SAVED_URL] 의 버전. */
    private var current: UUID = UUID.randomUUID()

    /** [ReadPages] 를 부른 이름. */
    private val looked = mutableListOf<String>()

    private val pages = object : ReadPages {
        override fun findCurrent(channelId: UUID, urls: Set<WebUrl>) = urls.associateWith { current }.also { looked += "current" }
        override fun findSeenSince(channelId: UUID, urls: Set<WebUrl>, since: Instant) =
            urls.associateWith { setOf(current) }.also { looked += "since" }

        override fun findLatest(conversationId: UUID, seqs: IntRange, urls: Set<WebUrl>) = error("쓰지 않는다")
        override fun body(channelId: UUID, versionId: UUID) = error("쓰지 않는다")
    }

    private fun service(at: Instant = now): TopicResearchService {
        val clock = Clock.fixed(at, ZoneOffset.UTC)
        val reader =
            SealedResearchReader(packs::get, { revision, keys -> reviews.filter { it.revision == revision && it.key in keys } }, research)
        // 조회의 판정은 권한, 멱등 기록, 감사를 쓰지 않는다
        val approvals = EvidenceApprovals(
            channelAccess(role = null), IdempotentRequests(unused), TopicReader(topics), research, reader, decisions, pages,
            FakeAuditStore(), clock,
        )
        return TopicResearchService(TopicReader(topics), research, reader, decisions, approvals, clock)
    }

    private val unused = object : IdempotencyStore {
        override fun claim(id: UUID, scope: RequestScope, request: IdempotentRequest) = error("쓰지 않는다")
        override fun find(scope: RequestScope, request: IdempotentRequest) = error("쓰지 않는다")
        override fun saveResponse(id: UUID, response: StoredResponse) = error("쓰지 않는다")
    }

    private fun get(revisionNo: Int? = null, at: Instant = now) = service(at).get(member, topic.id, revisionNo)

    private fun evidence(url: String? = null, locator: String = "첫 문단") =
        ClaimEvidence(source, locator, EvidenceRelation.SUPPORTS, url)

    private fun save(number: Int, vararg evidence: ClaimEvidence) {
        val revision = ResearchRevision(topic.channelId, topic.id, number)
        packs[revision] = ClaimPack(revision, listOf(Claim(subject, evidence.toList())))
    }

    private fun review(number: Int, item: ClaimEvidence, expiresAt: Instant? = null) {
        val saved = SourceVersion(PageProvider.HTTP, checkNotNull(WebUrl.parse(SAVED_URL)), originId = source, superseded = false)
        reviews += SourceReview(
            ResearchRevision(topic.channelId, topic.id, number), EvidenceKey(subject, item.sourceVersionId, item.locator),
            saved, locatorConfirmed = true, rightsConfirmed = true, expiresAt, EvidenceFinding.AUTHORITATIVE,
        )
    }

    private fun TopicResearch.claim() = checkNotNull(research).claims.single()

    @Test
    fun `the latest revision is read unless one is chosen`() {
        listOf(1, 2, 4).forEach { save(it, evidence()) }
        assertEquals(4 to 4, get().let { it.latestRevision to it.research?.researchRevision })
        assertEquals(4 to 1, get(1).let { it.latestRevision to it.research?.researchRevision })
        listOf(3, 5).forEach { missing -> assertThrows(ResourceNotFoundException::class.java) { get(missing) } }
    }

    @Test
    fun `a topic without research is not an error but a chosen revision is missing`() {
        val result = get()
        assertEquals(topic.id, result.topicId)
        assertNull(result.latestRevision)
        assertNull(result.research)
        assertNull(result.lastDecision)
        assertThrows(ResourceNotFoundException::class.java) { get(1) }
    }

    @Test
    fun `an outsider and an unknown topic get the same refusal`() {
        save(1, evidence())
        val outsider = Actor(UUID.randomUUID(), "outsider", admin = true)
        assertThrows(ResourceNotFoundException::class.java) { service().get(outsider, topic.id, null) }
        assertThrows(ResourceNotFoundException::class.java) { service().get(member, UUID.randomUUID(), null) }
    }

    @Test
    fun `the same revision becomes stale when its evidence expires`() {
        val item = evidence()
        val expiry = now.plusSeconds(60)
        save(1, item)
        review(1, item, expiresAt = expiry)
        assertEquals(VerificationStatus.SUPPORTED, get(at = expiry.minusNanos(1)).claim().status)
        val expired = get(at = expiry)
        assertEquals(VerificationStatus.STALE, expired.claim().status)
        assertEquals(expiry, expired.research?.checkedAt)
    }

    @Test
    fun `the saved address is shown and a different proposed one is unavailable`() {
        val item = evidence(url = "https://example.net/proposed")
        save(1, item)
        review(1, item)
        val claim = get().claim()
        assertEquals(VerificationStatus.UNAVAILABLE, claim.status)
        assertEquals(SAVED_URL, claim.evidence.single().page.url)
    }

    @Test
    fun `evidence without a review keeps its place and claims nothing`() {
        val checked = evidence(locator = "첫 문단")
        val unchecked = evidence(locator = "둘째 문단")
        save(1, unchecked, checked, checked)
        review(1, checked)
        val claim = get().claim()
        assertEquals(VerificationStatus.UNAVAILABLE, claim.status)
        assertEquals(listOf(false, true, true), claim.evidence.map { it.review != null })
        assertEquals(listOf("둘째 문단", "첫 문단", "첫 문단"), claim.evidence.map { it.item.locator })
    }

    @Test
    fun `a claim without evidence is read as insufficient`() {
        save(1)
        assertEquals(VerificationStatus.INSUFFICIENT, get().claim().status)
        assertEquals(emptyList<CheckedEvidence>(), get().claim().evidence)
    }

    @Test
    fun `every shape of the response matches the document`() {
        assertEquals(emptySet<String>(), violations())
        save(1, evidence())
        provider = PageProvider.FAKE
        assertEquals(emptySet<String>(), violations())
        provider = PageProvider.HTTP
        val limited = evidence(locator = "둘째 문단")
        save(2, evidence(), limited)
        review(2, evidence())
        review(2, limited, expiresAt = now.plusSeconds(60))
        assertEquals(emptySet<String>(), violations())
        // 지난 회차, 승인할 수 있는 회차, 유효한 승인이 있는 회차
        assertEquals(emptySet<String>(), violations("1"))
        current = source
        last = approved(2)
        assertNotNull(respond(null).research?.effectiveApprovalId)
        assertEquals(emptySet<String>(), violations())
    }

    /** 원문이 교체된 것은 주장의 상태가 아니라 승인할 수 없는 이유로 보인다. 만료는 [CheckedResearch.checkedAt] 의 시각으로 본다. */
    @Test
    fun `the latest revision shows why it cannot be approved and which approval counts`() {
        val item = evidence()
        val expiry = now.plusSeconds(60)
        listOf(1, 2).forEach { save(it, item) }
        review(2, item, expiresAt = expiry)
        last = approved(2)
        val replaced = checkNotNull(get().research)
        assertEquals(VerificationStatus.SUPPORTED, replaced.claims.single().status)
        assertEquals(setOf("claims/0") to null, checkNotNull(replaced.approval).run { problems.keys to effective })
        // 승인할 수 없으면 결정한 뒤의 읽기까지 찾지 않는다
        assertEquals(listOf("current"), looked)

        current = source
        val approvable = get(at = expiry.minusNanos(1))
        assertEquals(emptySet<String>() to last, checkNotNull(approvable.research?.approval).run { problems.keys to effective })
        assertEquals(setOf("claims/0") to null, checkNotNull(get(at = expiry).research?.approval).run { problems.keys to effective })
    }

    @Test
    fun `a past revision shows its hash and decision without looking up its pages`() {
        val item = evidence()
        listOf(1, 2).forEach { save(it, item) }
        last = approved(1)
        val past = get(1)
        assertNull(past.research?.approval)
        assertEquals(last, past.lastDecision)
        assertEquals(last?.subjectHash, past.research?.subjectHash)
        assertEquals(emptyList<String>(), looked)
    }

    /** [number] 회차에 지금 내린 승인. */
    private fun approved(number: Int) = EvidenceDecision(
        UUID.randomUUID(), topic.id, number, checkNotNull(get(number).research).subjectHash, ApprovalDecision.APPROVE, notes = null, now,
    ).also { looked.clear() }

    @Test
    fun `omitted refutations are shown without changing the verdict`() {
        val item = evidence()
        listOf(1, 2).forEach { save(it, item) }
        review(2, item)
        val dropped = subject.copy(claimId = UUID.randomUUID(), statement = "수리는 하루면 끝난다.")
        omitted += OmittedRefutation(1, dropped, refutingEvidenceCount = 2, confirmed = true)
        assertEquals(0, get(1).research?.omittedRefutations?.total)
        assertEquals(omitted, get().research?.omittedRefutations?.claims)
        assertEquals(VerificationStatus.SUPPORTED, get().claim().status)
        val response = respond(null).research?.omittedRefutations?.single()
        assertEquals(listOf(1, dropped.claimId, 2, dropped.statement, dropped.scope, 2, true), response?.let {
            listOf(it.researchRevision, it.claimId, it.version, it.statement, it.scope, it.refutingEvidenceCount, it.confirmed)
        })
        assertEquals(emptySet<String>(), violations())
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "0", "-1", "+1", "01", "1.0", " 1", "1,2", "2147483648", "latest"])
    fun `a revision that is not a positive integer is refused`(value: String) {
        val error = assertThrows(InvalidRequestException::class.java) { respond(value) }
        assertEquals(listOf("researchRevision"), error.details.map { it.path })
    }

    private fun violations(revision: String? = null) = Contracts.violations(
        Contracts.openApiSchema("TopicResearch"),
        Contracts.json.readTree(Contracts.json.writeValueAsString(respond(revision))),
    )

    private fun respond(revision: String?) = TopicResearchController(service()).get(
        Session(UUID.randomUUID(), member, "", "", now, MfaStatus(enrolled = false, pending = false, verifiedAt = null)),
        "${topic.id}", revision,
    )
}
