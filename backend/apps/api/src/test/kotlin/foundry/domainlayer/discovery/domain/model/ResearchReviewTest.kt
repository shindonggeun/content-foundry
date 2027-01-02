package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** #48. 검토를 붙일 자리, 원천, 이어 갈 반박 근거를 DB 없이 본다. */
class ResearchReviewTest {
    private val now = Instant.parse("2026-12-31T00:00:00Z")
    private val report = UUID.randomUUID()
    private val copy = UUID.randomUUID()
    private val other = UUID.randomUUID()

    /** [report] 와 주소가 같은 다음 버전. */
    private val updated = UUID.randomUUID()
    private val addresses = mapOf(
        report to "https://example.org/report", updated to "https://example.org/report",
        copy to "https://example.net/copy", other to "https://example.com/other",
    )

    private fun subject(statement: String) = ClaimSubject(UUID.randomUUID(), 1, statement, "해저 광케이블", ClaimType.FACT)

    private fun evidence(source: UUID, locator: String = "첫 문단", relation: EvidenceRelation = EvidenceRelation.SUPPORTS) =
        ClaimEvidence(source, locator, relation)

    private fun decide(
        vararg statements: Pair<UUID, UUID?>,
        known: Map<UUID, UUID> = emptyMap(),
        needed: Set<UUID> = statements.map { it.first }.toSet(),
        counted: Set<UUID> = needed,
    ) = decideOrigins(statements.map { (version, same) -> OriginStatement(version, same) }, addresses, known, needed, counted)

    private fun assertProblems(decision: OriginDecision, vararg paths: String) = assertEquals(paths.toSet(), decision.problems.keys)

    @Test
    fun `sources confirmed as separate get their own origins and copies share one`() {
        val decision = decide(report to null, copy to report, other to null)
        assertProblems(decision)
        val origins = decision.origins
        assertEquals(origins[report], origins[copy])
        assertNotEquals(origins[report], origins[other])
        assertEquals(setOf(report, copy, other), origins.keys)
    }

    @Test
    fun `an unconfirmed source is never assumed to be independent`() {
        val decision = decide(report to null, needed = setOf(report, copy, other))
        assertProblems(decision, "sources")
        val reason = decision.problems.getValue("sources")
        assertEquals(listOf(false, true, true), listOf(report, copy, other).map { "$it" in reason })
        // 검토하지 않는 원문의 원천은 묻지 않는다
        assertProblems(decide(report to null, needed = setOf(report)))
        // 가리킨 원문의 원천을 아무도 정하지 않았다
        assertProblems(decide(copy to report), "sources/0/sameOriginAs")
        assertProblems(decide(copy to report, known = mapOf(copy to UUID.randomUUID())), "sources/0/sameOriginAs")
    }

    @Test
    fun `decided origins are kept and cannot be restated differently`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val known = mapOf(report to first, copy to first, other to second)
        val kept = decide(needed = known.keys, known = known, counted = emptySet())
        assertProblems(kept)
        assertEquals(known, kept.origins)
        // 처음에 적은 그대로 다시 보내도 된다
        assertProblems(decide(report to null, copy to report, other to null, known = known))
        assertProblems(decide(copy to other, known = known), "sources/0/sameOriginAs")
        assertProblems(decide(copy to null, known = known), "sources/0/sameOriginAs")
        // 정해진 원천에 새 원문을 묶는다
        assertEquals(second, decide(copy to other, known = known - copy).origins[copy])
    }

    @Test
    fun `sources decided elsewhere are still compared the first time they are reviewed here`() {
        val known = mapOf(report to UUID.randomUUID(), other to UUID.randomUUID())
        val unstated = decide(known = known, needed = known.keys, counted = setOf(other))
        assertProblems(unstated, "sources")
        assertEquals(listOf(false, true), listOf(report, other).map { "$it" in unstated.problems.getValue("sources") })
        assertEquals(known, decide(other to null, known = known, needed = known.keys, counted = setOf(other)).origins)
        // 재인용이라고 적었는데 앞에서 따로 된 원자료로 정했으면 독립 원천으로 세지 않고 멈춘다
        assertProblems(decide(other to report, known = known), "sources/0/sameOriginAs")
        // 주소가 같아도 새 버전은 다시 견준다
        assertProblems(decide(known = known + (updated to known.getValue(report)), needed = setOf(updated)), "sources")
    }

    @Test
    fun `a source outside this revision can be named once its origin is decided`() {
        val outside = UUID.randomUUID()
        val origin = UUID.randomUUID()
        val decision = decide(copy to outside, other to null, known = mapOf(outside to origin))
        assertProblems(decision)
        assertEquals(setOf(copy, other), decision.origins.keys)
        assertEquals(origin, decision.origins[copy])
        assertProblems(decide(copy to outside), "sources/0/sameOriginAs")
    }

    @Test
    fun `versions of one address always share the origin`() {
        val origin = UUID.randomUUID()
        val known = mapOf(report to origin, updated to origin)
        assertProblems(decide(updated to null, known = known))
        // 옛 버전만 적으면 새 버전을 견준 것이 아니다
        assertProblems(decide(report to null, needed = setOf(report, updated)), "sources")
        assertProblems(decide(report to null, known = known, needed = setOf(report, updated)), "sources")
        val together = decide(report to null, updated to null)
        assertProblems(together)
        assertEquals(together.origins[report], together.origins[updated])
        assertProblems(decide(report to null, other to null, updated to other), "sources/2/sameOriginAs")
        val split = mapOf(copy to UUID.randomUUID(), other to UUID.randomUUID())
        assertProblems(decide(report to copy, updated to other, known = split), "sources/1/sameOriginAs")
    }

    @Test
    fun `chains cycles self references and unknown versions are refused`() {
        val unknown = UUID.randomUUID()
        assertProblems(decide(report to report), "sources/0/sameOriginAs")
        assertProblems(decide(report to copy, copy to report), "sources/0/sameOriginAs", "sources/1/sameOriginAs")
        assertProblems(decide(report to copy, copy to other, other to null), "sources/0/sameOriginAs")
        assertProblems(decide(report to unknown), "sources/0/sameOriginAs")
        assertProblems(decide(unknown to null, needed = emptySet()), "sources/0/sourceVersionId")
        assertProblems(decide(report to null, report to null), "sources/1/sourceVersionId")
        // 이미 정한 원천과 맞아도 순환은 받지 않는다
        val known = mapOf(report to unknown, copy to unknown)
        assertProblems(decide(report to copy, copy to report, known = known), "sources/0/sameOriginAs", "sources/1/sameOriginAs")
    }

    @Test
    fun `reviews must point at one real piece of evidence each`() {
        val claim = Claim(subject("수리선이 잇는다."), listOf(evidence(report), evidence(report), evidence(copy), evidence(other)))
        val pack = ClaimPack(ResearchRevision(UUID.randomUUID(), UUID.randomUUID(), 1), listOf(claim))
        val id = claim.subject.claimId
        fun review(index: Int, claimId: UUID = id, expiresAt: Instant? = null) =
            NewReview(claimId, index, EvidenceFinding.DIRECT, locatorConfirmed = true, rightsConfirmed = true, expiresAt)
        fun problems(vararg reviews: NewReview) = pack.reviewProblems(reviews.toList(), setOf(report, copy), emptyMap(), now).keys

        assertEquals(emptySet<String>(), problems(review(0), review(2, expiresAt = now.plusNanos(1))))
        assertEquals(claim.keyOf(claim.evidence[2]), pack.keyOf(review(2)))
        assertEquals(setOf("reviews/0/claimId"), problems(review(0, claimId = UUID.randomUUID())))
        assertEquals(setOf("reviews/1/evidenceIndex"), problems(review(0), review(4)))
        assertEquals(setOf("reviews/0/evidenceIndex"), problems(review(3)), "가짜 원문")
        // 순번이 달라도 같은 위치면 같은 근거다
        assertEquals(setOf("reviews/1", "reviews/2"), problems(review(0), review(0), review(1)))
        assertEquals(setOf("reviews/0/expiresAt"), problems(review(0, expiresAt = now)))
    }

    @Test
    fun `a confirmed refutation is only replaced by another confirmed finding`() {
        val claim = Claim(subject("수리선이 잇는다."), listOf(evidence(report)))
        val pack = ClaimPack(ResearchRevision(UUID.randomUUID(), UUID.randomUUID(), 1), listOf(claim))
        val key = claim.keyOf(claim.evidence.single())
        val source = SourceVersion(PageProvider.HTTP, checkNotNull(WebUrl.parse(addresses.getValue(report))), report, superseded = false)
        fun refused(before: EvidenceFinding, finding: EvidenceFinding, located: Boolean) = pack.reviewProblems(
            listOf(NewReview(claim.subject.claimId, 0, finding, located, rightsConfirmed = true, expiresAt = null)), setOf(report),
            mapOf(key to SourceReview(pack.revision, key, source, true, true, null, before)), now,
        ).keys
        val at = setOf("reviews/0/finding")
        assertEquals(at, refused(EvidenceFinding.REFUTES, EvidenceFinding.UNCHECKED, true))
        assertEquals(at, refused(EvidenceFinding.REFUTES, EvidenceFinding.DIRECT, false))
        assertEquals(emptySet<String>(), refused(EvidenceFinding.REFUTES, EvidenceFinding.CONTEXT, true))
        assertEquals(emptySet<String>(), refused(EvidenceFinding.REFUTES, EvidenceFinding.REFUTES, false))
        assertEquals(emptySet<String>(), refused(EvidenceFinding.DIRECT, EvidenceFinding.UNCHECKED, false))
    }

    @Test
    fun `open refutations of the same claim are kept`() {
        val proposed = evidence(report, "반박 문단", EvidenceRelation.REFUTES)
        val found = evidence(copy, "지지로 냈지만 반증")
        val support = evidence(other)
        val claim = Claim(subject("수리선이 잇는다."), listOf(proposed, support, found, proposed))
        val revision = ResearchRevision(UUID.randomUUID(), UUID.randomUUID(), 1)
        val source = SourceVersion(PageProvider.HTTP, checkNotNull(WebUrl.parse("https://example.net/copy")), copy, superseded = false)
        fun reviews(vararg findings: Pair<ClaimEvidence, EvidenceFinding>, confirmed: Boolean = true) =
            findings.associate { (item, finding) ->
                claim.keyOf(item) to SourceReview(revision, claim.keyOf(item), source, confirmed, true, null, finding)
            }
        fun values(items: List<ClaimEvidence>) = items.map { Triple(it.sourceVersionId, it.locator, it.relation) }
        fun assertKept(expected: List<ClaimEvidence>, vararg cited: ClaimEvidence, reviews: Map<EvidenceKey, SourceReview>) =
            assertEquals(values(expected), values(claim.withRefutations(cited.toList(), reviews)))

        val reviewed = reviews(found to EvidenceFinding.REFUTES, support to EvidenceFinding.DIRECT)
        assertKept(listOf(proposed, found), reviews = reviewed)
        assertKept(listOf(proposed), reviews = emptyMap())
        val sameText = evidence(other, proposed.locator)
        assertKept(listOf(sameText, support, proposed, found), sameText, support, reviews = reviewed)
        assertKept(listOf(found, proposed), found, proposed, reviews = reviewed)
        // 검토하지 않은 반박은 관계를 바꿔 적어도 반박으로 남는다
        val flipped = evidence(report, proposed.locator)
        assertKept(listOf(proposed), flipped, reviews = emptyMap())
        assertKept(listOf(proposed), flipped, reviews = reviews(proposed to EvidenceFinding.UNCHECKED))
        assertKept(listOf(proposed), flipped, reviews = reviews(proposed to EvidenceFinding.CONTEXT, confirmed = false))
        // 사람이 위치를 확인하고 반증이 아니라고 했으면 놓아준다
        val settled = reviews(proposed to EvidenceFinding.CONTEXT)
        assertKept(listOf(flipped), flipped, reviews = settled)
        assertKept(emptyList(), reviews = settled)
    }

    /** 반박으로 적은 근거와 반증으로 검토한 근거 가운데 하나만 있어도 초안에 쓰지 않는다. 다른 회차의 검토는 보지 않는다. */
    @Test
    fun `claims with any refutation are not used for a draft`() {
        val refuting = evidence(copy, relation = EvidenceRelation.REFUTES)
        val context = evidence(other, relation = EvidenceRelation.CONTEXT)
        val supported = Claim(subject("수리선이 잇는다."), listOf(evidence(report), context))
        val proposed = Claim(subject("잠수부가 잇는다."), listOf(evidence(report), refuting))
        val found = Claim(subject("하루면 잇는다."), listOf(context, evidence(report)))
        val bare = Claim(subject("왜 끊어지나"), emptyList())
        val pack = ClaimPack(ResearchRevision(UUID.randomUUID(), UUID.randomUUID(), 2), listOf(supported, proposed, found, bare))
        val source = SourceVersion(PageProvider.HTTP, checkNotNull(WebUrl.parse(addresses.getValue(report))), report, superseded = false)
        fun review(claim: Claim, item: ClaimEvidence, finding: EvidenceFinding, revision: ResearchRevision = pack.revision) =
            SourceReview(revision, claim.keyOf(item), source, locatorConfirmed = true, rightsConfirmed = true, null, finding)

        val none = OmittedRefutations(0, emptyList())
        assertEquals(listOf(supported, found, bare), pack.unrefuted(emptyList(), none))
        val reviews = listOf(
            review(supported, evidence(report), EvidenceFinding.DIRECT), review(found, evidence(report), EvidenceFinding.REFUTES),
            // 반박이 아니라고 검토했어도 그렇게 적은 근거가 남아 있다
            review(proposed, refuting, EvidenceFinding.CONTEXT),
        )
        assertEquals(listOf(supported, bare), pack.unrefuted(reviews, none))
        val before = pack.revision.copy(researchRevision = 1)
        assertEquals(listOf(supported, found, bare), pack.unrefuted(listOf(review(found, evidence(report), EvidenceFinding.REFUTES, before)), none))

        // 앞 회차에서 반박과 함께 빠진 주장이 새 ID 로 돌아왔다. 문장이 같아도 범위나 유형이 다르면 다른 주장이다
        fun gone(subject: ClaimSubject) =
            OmittedRefutations(1, listOf(OmittedRefutation(1, subject.copy(claimId = UUID.randomUUID()), 1, confirmed = true)))
        assertEquals(listOf(found, bare), pack.unrefuted(emptyList(), gone(supported.subject)))
        listOf(supported.subject.copy(scope = "다른 바다"), supported.subject.copy(type = ClaimType.OPINION)).forEach {
            assertEquals(listOf(supported, found, bare), pack.unrefuted(emptyList(), gone(it)))
        }
    }
}
