package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** P2-52: 근거 승인의 해시와 승인할 수 없는 이유. */
class EvidenceApprovalTest {
    private companion object {
        const val ADDRESS = "https://example.org/standard"
        val NOW: Instant = Instant.parse("2026-12-31T00:00:00Z")

        fun id(number: Int): UUID = UUID.fromString("00000000-0000-0000-0000-%012d".format(number))

        val OMITTED = listOf(
            omitted(2, ClaimSubject(id(13), 4, "주장 13", "범위", ClaimType.FACT), refuting = 2, confirmed = true),
            omitted(1, ClaimSubject(id(14), 1, "주장 14", "범위", ClaimType.FACT), refuting = 1, confirmed = false),
        )

        fun omitted(revision: Int, subject: ClaimSubject, refuting: Int, confirmed: Boolean) =
            OmittedRefutation(revision, subject, refuting, confirmed)
    }

    /**
     * 사실 주장 하나와 의견 하나. 사실 주장의 근거는 검토한 규격의 표와 검토하지 않은 부록이다. 해시에 들어가는 값을 하나씩
     * 바꾼다. 조회 시각과 파일 연결은 해시 함수가 받지 않는다.
     */
    private data class Input(
        val topic: UUID = id(2),
        val number: Int = 3,
        val fact: ClaimSubject = ClaimSubject(id(11), 2, "전송 속도는 1 Gbit/s다.", "규격 1판", ClaimType.FACT),
        val opinion: ClaimSubject = ClaimSubject(id(12), 1, "충분히 빠르다.", "의견", ClaimType.OPINION),
        val source: UUID = id(21),
        val locator: String = "표 1",
        val relation: EvidenceRelation = EvidenceRelation.SUPPORTS,
        val url: String? = ADDRESS,
        val reviewed: Boolean = true,
        val finding: EvidenceFinding = EvidenceFinding.AUTHORITATIVE,
        val located: Boolean = true,
        val rights: Boolean = true,
        val expires: Instant? = Instant.parse("2027-01-01T00:00:00.123456Z"),
        val origin: UUID = id(31),
        val superseded: Boolean = false,
        val evidence: (List<ClaimEvidence>) -> List<ClaimEvidence> = { it },
        val claims: (List<Claim>) -> List<Claim> = { it },
        val omitted: List<OmittedRefutation> = OMITTED,
        val omittedTotal: Int = 3,
    ) {
        private val table = ClaimEvidence(source, locator, relation, url)
        private val appendix = ClaimEvidence(id(22), "부록", EvidenceRelation.CONTEXT)
        val pack = ClaimPack(
            ResearchRevision(id(1), topic, number),
            claims(listOf(Claim(fact, evidence(listOf(table, appendix))), Claim(opinion, emptyList()))),
        )
        val reviews = if (!reviewed) emptyList() else listOf(
            SourceReview(
                pack.revision, EvidenceKey(fact, source, locator),
                SourceVersion(PageProvider.HTTP, checkNotNull(WebUrl.parse(ADDRESS)), origin, superseded),
                located, rights, expires, finding,
            ),
        )

        fun hash() = pack.evidenceSubjectHash(reviews, OmittedRefutations(omittedTotal, omitted))

        /** 검토한 표만 인용한다. [current] 는 채널이 그 주소를 가장 최근에 읽은 버전이다. */
        fun problems(current: UUID? = source, now: Instant = NOW, omitted: OmittedRefutations = OmittedRefutations(0, emptyList())) =
            copy(evidence = { it.take(1) }).run {
                val pages = listOfNotNull(current).associateBy { checkNotNull(WebUrl.parse(ADDRESS)) }
                pack.evidenceProblems(reviews, omitted, pages, now)
            }
    }

    private val base = Input()

    /** 기준값은 이 코드가 아니라 규칙만 보고 따로 계산했다. 규칙을 바꾸려면 approval-evidence-v2 로 올린다. */
    @Test
    fun `stored evidence hashes stay valid`() {
        assertEquals("8ae4f8686e3acdb89fa7ca1e780aa078ad31a3df6a0fce3c36ad6751291073ef", base.hash())
    }

    @Test
    fun `any change to what was reviewed changes the hash`() {
        val gone = OMITTED[0]
        fun changedOmission(change: OmittedRefutation) = base.copy(omitted = listOf(change, OMITTED[1]))
        val others = listOf(
            base.copy(topic = id(9)),
            base.copy(number = 4),
            base.copy(fact = base.fact.copy(claimId = id(19))),
            base.copy(fact = base.fact.copy(version = 3)),
            base.copy(fact = base.fact.copy(statement = "전송 속도는 10 Gbit/s다.")),
            base.copy(fact = base.fact.copy(scope = "규격 2판")),
            base.copy(fact = base.fact.copy(type = ClaimType.ASSUMPTION)),
            // 주장이나 근거를 빼거나 순서만 바꾼다
            base.copy(claims = { it.reversed() }),
            base.copy(claims = { it.take(1) }),
            base.copy(evidence = { it.reversed() }),
            base.copy(evidence = { it.take(1) }),
            base.copy(evidence = { it + it.last() }),
            base.copy(source = id(29)),
            base.copy(locator = "표 2"),
            base.copy(relation = EvidenceRelation.REFUTES),
            base.copy(url = null),
            base.copy(url = "$ADDRESS/2"),
            base.copy(reviewed = false),
            base.copy(finding = EvidenceFinding.DIRECT),
            base.copy(located = false),
            base.copy(rights = false),
            base.copy(expires = null),
            base.copy(expires = base.expires?.plusNanos(1000)),
            base.copy(origin = id(39)),
            base.copy(superseded = true),
            base.copy(omittedTotal = 4),
            base.copy(omitted = OMITTED.take(1)),
            changedOmission(omitted(3, gone.subject, 2, confirmed = true)),
            changedOmission(omitted(2, gone.subject.copy(claimId = id(19)), 2, confirmed = true)),
            changedOmission(omitted(2, gone.subject.copy(version = 5), 2, confirmed = true)),
            changedOmission(omitted(2, gone.subject, 3, confirmed = true)),
            changedOmission(omitted(2, gone.subject, 2, confirmed = false)),
        )
        assertEquals(others.size + 1, (others + base).map { it.hash() }.toSet().size)
    }

    /** 화면에 보이는 순서는 확인한 반증이 먼저다. 그 순서를 바꿔도 받은 승인이 무효가 되지 않는다. */
    @Test
    fun `the listed order of omitted refutations does not matter`() {
        assertEquals(base.hash(), base.copy(omitted = OMITTED.reversed()).hash())
        val sameRevision = OMITTED + omitted(1, OMITTED[0].subject.copy(claimId = id(10)), 1, confirmed = true)
        assertEquals(base.copy(omitted = sameRevision).hash(), base.copy(omitted = sameRevision.reversed()).hash())
    }

    @Test
    fun `every fact must be supported now`() {
        assertEquals(emptyMap<String, String>(), base.problems())
        fun refused(status: VerificationStatus, input: Input = base, current: UUID? = input.source, now: Instant = NOW) {
            // 의견을 앞에 두어, 이름이 사실 주장끼리가 아니라 회차 안의 순서인지 본다
            val problems = input.copy(claims = { it.reversed() }).problems(current, now)
            assertEquals(mapOf("claims/1" to "근거로 확인되지 않은 사실 주장입니다($status)"), problems)
        }
        refused(VerificationStatus.UNAVAILABLE, base.copy(reviewed = false))
        refused(VerificationStatus.CONTRADICTED, base.copy(finding = EvidenceFinding.REFUTES))
        refused(VerificationStatus.UNVERIFIED, base.copy(rights = false))
        refused(VerificationStatus.PARTIAL, base.copy(finding = EvidenceFinding.PARTIAL))
        refused(VerificationStatus.INSUFFICIENT, base.copy(finding = EvidenceFinding.DIRECT))
        refused(VerificationStatus.STALE, now = checkNotNull(base.expires))
        // 봉인할 때 이미 교체된 원문은 지금 최근 버전이어도 조회와 같이 STALE 이다
        refused(VerificationStatus.STALE, base.copy(superseded = true))
        // 봉인한 뒤에 다른 버전을 읽었거나, 읽은 기록을 찾지 못한다. 본문이 되돌아오면 처음의 확인대로 문제가 없다
        refused(VerificationStatus.STALE, current = id(29))
        refused(VerificationStatus.STALE, current = null)
    }

    @Test
    fun `claims other than facts are not counted`() {
        ClaimType.entries.filter { it != ClaimType.FACT }.forEach { type ->
            val input = base.copy(fact = base.fact.copy(type = type))
            assertEquals(emptyMap<String, String>(), input.problems(), "$type")
            // 사실 주장이 하나도 없는 회차에서는 원문이 바뀌어도 막지 않는다
            assertEquals(emptyMap<String, String>(), input.problems(current = id(29)), "$type")
        }
    }

    /** 사실이 아닌 주장도 반증되면 막는다. 반증한 원문이 만료되거나 교체돼 판정이 STALE 로 바뀌어도 통과시키지 않는다. */
    @Test
    fun `a refuted claim is refused whatever its type`() {
        ClaimType.entries.filter { it != ClaimType.FACT }.forEach { type ->
            val input = base.copy(fact = base.fact.copy(type = type), finding = EvidenceFinding.REFUTES)
            val refused = mapOf("claims/0" to "반증으로 검토한 근거가 있는 주장입니다")
            assertEquals(refused, input.problems(), "$type")
            assertEquals(refused, input.problems(current = id(29)), "$type")
            assertEquals(refused, input.problems(now = checkNotNull(input.expires)), "$type")
        }
    }

    @Test
    fun `every omitted refutation must be visible`() {
        val claims = List(200) { omitted(1, base.fact.copy(claimId = id(1000 + it)), 1, confirmed = false) }
        assertEquals(emptyMap<String, String>(), base.problems(omitted = OmittedRefutations(200, claims)))
        assertEquals(setOf("omittedRefutations"), base.problems(omitted = OmittedRefutations(201, claims)).keys)
    }
}
