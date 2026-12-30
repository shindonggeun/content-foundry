package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import java.time.Instant
import java.util.UUID

/** 검토는 특정 문장과 원문 위치 한 쌍에만 적용한다. 외부에서 제안한 관계는 키에 넣지 않는다. */
data class EvidenceKey(val subject: ClaimSubject, val sourceVersionId: UUID, val locator: String) {
    override fun toString() = "EvidenceKey(subject=$subject, sourceVersionId=$sourceVersionId)"
}

/** DIRECT는 독립 원천 하나, AUTHORITATIVE는 해당 범위의 공식 규격 하나로 충분하다고 검토한 경우다. */
enum class EvidenceFinding { UNCHECKED, DIRECT, AUTHORITATIVE, PARTIAL, REFUTES, CONTEXT }

/** 같은 원자료의 재인용은 같은 원천으로 묶는다. 한 버전은 위치가 달라도 같은 원천과 주소를 갖는다. */
data class SourceVersion(val provider: PageProvider, val url: WebUrl, val originId: UUID, val superseded: Boolean) {
    override fun toString() = "SourceVersion(provider=$provider, originId=$originId)"
}

/** 신뢰하는 검토 기록이다. 원문에서 범위·시점·단위까지 검토하기 전에는 UNCHECKED로 둔다. */
class SourceReview(
    val revision: ResearchRevision,
    val key: EvidenceKey,
    val source: SourceVersion,
    val locatorConfirmed: Boolean,
    val rightsConfirmed: Boolean,
    val expiresAt: Instant?,
    val finding: EvidenceFinding,
)

class ClaimVerdict(val claimId: UUID, val version: Int, val status: VerificationStatus)

class PackVerdict(val revision: ResearchRevision, verdicts: List<ClaimVerdict>) {
    val claims: List<ClaimVerdict> = java.util.List.copyOf(verdicts)
}

/** 최신 반증을 먼저 드러낸다. 불완전한 근거를 버리고 남은 지지만으로 통과시키지 않는다. */
fun ClaimPack.verify(reviews: Collection<SourceReview>, now: Instant): PackVerdict {
    // 한 버전의 여러 위치에 서로 다른 원천 ID가 붙어도 독립 근거 두 개로 세지 않는다.
    val byKey = reviews.filter { it.revision == revision }
        .groupBy { it.key.sourceVersionId }.values
        .filter { rows -> rows.all { it.source == rows.first().source } }
        .flatten().groupBy { it.key }
    val verdicts = claims.map { claim ->
        val status = claim.status(byKey, now)
        ClaimVerdict(claim.subject.claimId, claim.subject.version, status)
    }
    return PackVerdict(revision, verdicts)
}

private fun Claim.status(reviews: Map<EvidenceKey, List<SourceReview>>, now: Instant): VerificationStatus {
    val origins = mutableSetOf<UUID>()
    val addresses = mutableSetOf<WebUrl>()
    var authoritative = false
    var partial = false
    var unavailable = false
    var stale = false
    var unverified = false
    for (item in evidence) {
        val review = reviews[EvidenceKey(subject, item.sourceVersionId, item.locator)]?.singleOrNull()
        when {
            review == null || review.source.provider != PageProvider.HTTP || !review.locatorConfirmed ||
                (item.url != null && item.url != review.source.url.value) -> unavailable = true
            review.source.superseded || (review.expiresAt != null && now >= review.expiresAt) -> stale = true
            review.finding == EvidenceFinding.REFUTES -> return VerificationStatus.CONTRADICTED
            !review.rightsConfirmed || review.finding == EvidenceFinding.UNCHECKED -> unverified = true
            review.finding == EvidenceFinding.CONTEXT -> if (item.relation != EvidenceRelation.CONTEXT) unverified = true
            item.relation != EvidenceRelation.SUPPORTS -> unverified = true
            review.finding == EvidenceFinding.AUTHORITATIVE -> authoritative = true
            review.finding == EvidenceFinding.PARTIAL -> partial = true
            review.finding == EvidenceFinding.DIRECT -> {
                origins.add(review.source.originId)
                addresses.add(review.source.url)
            }
        }
    }
    return when {
        unavailable -> VerificationStatus.UNAVAILABLE
        stale -> VerificationStatus.STALE
        unverified || subject.type != ClaimType.FACT -> VerificationStatus.UNVERIFIED
        authoritative || (origins.size >= 2 && addresses.size >= 2) -> VerificationStatus.SUPPORTED
        partial -> VerificationStatus.PARTIAL
        else -> VerificationStatus.INSUFFICIENT
    }
}
