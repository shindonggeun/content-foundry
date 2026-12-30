package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant
import java.util.UUID

class ClaimVerificationTest {
    private val now = Instant.parse("2026-12-30T00:00:00Z")
    private val revision = ResearchRevision(UUID.randomUUID(), UUID.randomUUID(), 1)
    private val subject = ClaimSubject(UUID.randomUUID(), 1, "전송 속도는 1 Gbit/s다.", "규격 1판", ClaimType.FACT)
    private val url = "https://example.org/standard"
    private val first = ClaimEvidence(UUID.randomUUID(), "표 1", EvidenceRelation.SUPPORTS, url)
    private val second = ClaimEvidence(UUID.randomUUID(), "표 2", EvidenceRelation.SUPPORTS)
    private val against = ClaimEvidence(UUID.randomUUID(), "부록", EvidenceRelation.REFUTES)

    private fun review(
        item: ClaimEvidence = first,
        finding: EvidenceFinding = EvidenceFinding.AUTHORITATIVE,
        origin: UUID = item.sourceVersionId,
        expires: Instant? = null,
        changed: Boolean = false,
        located: Boolean = true,
        rights: Boolean = true,
        provider: PageProvider = PageProvider.HTTP,
        address: String = url,
        scope: ResearchRevision = revision,
        claim: ClaimSubject = subject,
    ) = SourceReview(
        scope, EvidenceKey(claim, item.sourceVersionId, item.locator),
        SourceVersion(provider, checkNotNull(WebUrl.parse(address)), origin, changed), located, rights, expires, finding,
    )

    private fun status(
        vararg reviews: SourceReview,
        refs: List<ClaimEvidence> = listOf(first),
        claim: ClaimSubject = subject,
    ) = ClaimPack(revision, listOf(Claim(claim, refs))).verify(reviews.toList(), now).claims.single().status

    @Test
    fun `verified originals must be in the same channel topic and research revision`() {
        assertEquals(VerificationStatus.UNAVAILABLE, status())
        listOf(
            review(provider = PageProvider.FAKE), review(located = false), review(address = "$url/other"), review(second),
            review(scope = revision.copy(channelId = UUID.randomUUID())), review(scope = revision.copy(topicId = UUID.randomUUID())),
            review(scope = revision.copy(researchRevision = 2)), review(claim = subject.copy(version = 2)),
            review(claim = subject.copy(statement = "100 Gbit/s")), review(claim = subject.copy(scope = "규격 2판")),
            review(ClaimEvidence(first.sourceVersionId, "표 3", EvidenceRelation.SUPPORTS)),
        ).forEach { assertEquals(VerificationStatus.UNAVAILABLE, status(it)) }
        assertEquals(VerificationStatus.UNAVAILABLE, status(review(), review()))
        assertEquals(VerificationStatus.UNAVAILABLE, status(review(), refs = listOf(first, second)))
    }

    @Test
    fun `expiry is inclusive and replaced originals cannot be revived by another support`() {
        assertEquals(VerificationStatus.SUPPORTED, status(review(expires = now.plusNanos(1))))
        listOf(review(expires = now), review(expires = now.minusSeconds(1)), review(changed = true)).forEach {
            assertEquals(VerificationStatus.STALE, status(it, review(second), refs = listOf(first, second)))
        }
    }

    @Test
    fun `a current refutation wins regardless of order and cannot be relabelled by a model`() {
        val denial = review(against, EvidenceFinding.REFUTES)
        listOf(listOf(first, against), listOf(against, first)).forEach {
            assertEquals(VerificationStatus.CONTRADICTED, status(review(), denial, refs = it))
        }
        assertEquals(VerificationStatus.CONTRADICTED, status(denial, refs = listOf(against)))
        assertEquals(VerificationStatus.CONTRADICTED, status(review(finding = EvidenceFinding.REFUTES)))
        assertEquals(VerificationStatus.STALE, status(review(against, EvidenceFinding.REFUTES, expires = now), refs = listOf(against)))
    }

    @Test
    fun `independence counts origins not citations and direct authority is scoped`() {
        val direct = review(finding = EvidenceFinding.DIRECT)
        val refs = listOf(first, second)
        assertEquals(VerificationStatus.INSUFFICIENT, status(direct, refs = listOf(first, first)))
        val separate = "https://other.example.org/report"
        val syndicated = review(second, EvidenceFinding.DIRECT, first.sourceVersionId, address = separate)
        val independent = review(second, EvidenceFinding.DIRECT, address = separate)
        assertEquals(VerificationStatus.INSUFFICIENT, status(direct, syndicated, refs = refs))
        assertEquals(VerificationStatus.INSUFFICIENT, status(direct, review(second, EvidenceFinding.DIRECT), refs = refs))
        assertEquals(VerificationStatus.SUPPORTED, status(direct, independent, refs = refs))
        assertEquals(VerificationStatus.SUPPORTED, status(review()))
    }

    @Test
    fun `inconsistent metadata for one source version cannot invent independent support`() {
        val next = ClaimEvidence(first.sourceVersionId, "표 2", EvidenceRelation.SUPPORTS)
        val direct = review(finding = EvidenceFinding.DIRECT)
        val refs = listOf(first, next)
        assertEquals(VerificationStatus.INSUFFICIENT, status(direct, review(next, EvidenceFinding.DIRECT), refs = refs))
        listOf(
            review(next, EvidenceFinding.DIRECT, UUID.randomUUID()),
            review(next, address = "$url/other"),
            review(next, changed = true),
        ).forEach { assertEquals(VerificationStatus.UNAVAILABLE, status(direct, it, refs = refs)) }
        assertEquals(VerificationStatus.UNVERIFIED, status(review(rights = false)))
    }

    @Test
    fun `no evidence context partial and unchecked findings stay distinct`() {
        val context = ClaimEvidence(first.sourceVersionId, first.locator, EvidenceRelation.CONTEXT)
        assertEquals(VerificationStatus.INSUFFICIENT, status(refs = emptyList()))
        assertEquals(VerificationStatus.INSUFFICIENT, status(review(context, EvidenceFinding.CONTEXT), refs = listOf(context)))
        assertEquals(VerificationStatus.UNVERIFIED, status(review(finding = EvidenceFinding.CONTEXT)))
        assertEquals(VerificationStatus.UNVERIFIED, status(review(finding = EvidenceFinding.UNCHECKED)))
        assertEquals(VerificationStatus.PARTIAL, status(review(finding = EvidenceFinding.PARTIAL)))
    }

    @ParameterizedTest
    @EnumSource(ClaimType::class, names = ["FACT"], mode = EnumSource.Mode.EXCLUDE)
    fun `non facts are never verified as facts`(type: ClaimType) {
        val candidate = subject.copy(type = type)
        assertEquals(VerificationStatus.UNVERIFIED, status(review(claim = candidate), claim = candidate))
    }

    @Test
    fun `pack limits and duplicate ids are checked before resolution`() {
        val claim = Claim(subject, listOf(first))
        assertThrows(IllegalArgumentException::class.java) { ClaimPack(revision, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { ClaimPack(revision, listOf(claim, Claim(subject.copy(version = 2), emptyList()))) }
        val many = List(201) { Claim(subject.copy(claimId = UUID.randomUUID()), emptyList()) }
        ClaimPack(revision, many.take(200))
        assertThrows(IllegalArgumentException::class.java) { ClaimPack(revision, many) }
        assertThrows(IllegalArgumentException::class.java) { Claim(subject, List(51) { first }) }
        assertThrows(IllegalArgumentException::class.java) { subject.copy(version = 0) }
        assertThrows(IllegalArgumentException::class.java) { revision.copy(researchRevision = 0) }
        assertThrows(IllegalArgumentException::class.java) { subject.copy(scope = " ") }
        assertThrows(IllegalArgumentException::class.java) { subject.copy(statement = "가".repeat(2001)) }
        assertThrows(IllegalArgumentException::class.java) { ClaimEvidence(UUID.randomUUID(), " ", EvidenceRelation.SUPPORTS) }
        assertThrows(IllegalArgumentException::class.java) { ClaimEvidence(UUID.randomUUID(), "1", EvidenceRelation.SUPPORTS, "file:///tmp") }
        subject.copy(statement = "😀".repeat(2000))
    }

    @Test
    fun `all v1 fixtures use domain vocabulary and supplied status grants no trust`() {
        val schema = Contracts.read("claim-pack.schema.json")
        fun values(path: String) = schema.at(path).toList().map { it.asString() }.toSet()
        val fields = "/\$defs/claim/properties"
        assertEquals(VerificationStatus.entries.map { it.name }.toSet(), values("$fields/verificationStatus/enum"))
        assertEquals(ClaimType.entries.map { it.name }.toSet(), values("$fields/type/enum"))
        assertEquals(EvidenceRelation.entries.map { it.name }.toSet(), values("/\$defs/evidence/properties/relation/enum"))
        Contracts.read("fixtures/claim-pack.valid.json").forEach { pack ->
            val scope = ResearchRevision(revision.channelId, UUID.fromString(pack["topicId"].asString()), pack["researchRevision"].asInt())
            val claims = pack["claims"].toList().map { row ->
                val candidate = ClaimSubject(
                    UUID.fromString(row["claimId"].asString()), row["version"].asInt(), row["statement"].asString(),
                    row["scope"].asString(), ClaimType.valueOf(row["type"].asString()),
                )
                Claim(candidate, row["evidence"].toList().map {
                    ClaimEvidence(
                        UUID.fromString(it["sourceVersionId"].asString()), it["locator"].asString(),
                        EvidenceRelation.valueOf(it["relation"].asString()), it["url"]?.asString(),
                    )
                })
            }
            val result = ClaimPack(scope, claims).verify(emptyList(), now)
            assertFalse(result.claims.any { it.status == VerificationStatus.SUPPORTED })
        }
    }
}
