package foundry.domainlayer.discovery.domain.model

import java.time.Instant
import java.util.UUID

/** 사람이 근거 하나를 원문과 견준 결과. [evidenceIndex] 는 그 주장의 근거 순서이고 0부터 센다. */
class NewReview(
    val claimId: UUID,
    val evidenceIndex: Int,
    val finding: EvidenceFinding,
    val locatorConfirmed: Boolean,
    val rightsConfirmed: Boolean,
    val expiresAt: Instant?,
)

/** 원문 버전의 원천을 사람이 확인한 것. [sameOriginAs] 가 null 이면 이 회차의 다른 원문과 따로 된 원자료다. */
class OriginStatement(val sourceVersionId: UUID, val sameOriginAs: UUID?)

/** [problems] 가 비었을 때만 [origins] 를 쓴다. 키는 원문 버전의 ID 다. */
class OriginDecision(val origins: Map<UUID, UUID>, val problems: Map<String, String>)

/**
 * 이 회차에 붙일 수 없는 검토와 이유. 이름은 `reviews/0/claimId` 처럼 앞의 `/` 를 뺀 JSON Pointer 다.
 * [readable] 은 이 회차가 인용한 원문 버전 가운데 가짜가 아닌 것, [saved] 는 이 회차에 이미 있는 검토다.
 */
fun ClaimPack.reviewProblems(
    reviews: List<NewReview>,
    readable: Set<UUID>,
    saved: Map<EvidenceKey, SourceReview>,
    now: Instant,
): Map<String, String> = buildMap {
    val byId = claims.associateBy { it.subject.claimId }
    val seen = mutableSetOf<EvidenceKey>()
    reviews.forEachIndexed { index, review ->
        val at = "reviews/$index"
        val claim = byId[review.claimId]
        val item = claim?.evidence?.getOrNull(review.evidenceIndex)
        when {
            claim == null -> put("$at/claimId", "이 회차의 주장이 아닙니다")
            item == null -> put("$at/evidenceIndex", "이 주장에 없는 근거입니다")
            item.sourceVersionId !in readable -> put("$at/evidenceIndex", "가짜 원문은 검토할 수 없습니다")
            // 같은 위치를 여러 번 인용했으면 순번이 달라도 검토는 하나다
            !seen.add(claim.keyOf(item)) -> put(at, "앞의 검토와 같은 근거입니다")
            // 확인을 미루는 검토로 덮으면 찾은 반증이 다음 회차에서 조용히 빠진다
            saved[claim.keyOf(item)]?.finding == EvidenceFinding.REFUTES && review.finding != EvidenceFinding.REFUTES &&
                !settles(review.finding, review.locatorConfirmed) ->
                put("$at/finding", "반증으로 검토한 근거입니다. 위치를 확인하고 다른 결과를 적어야 바꿀 수 있습니다")
        }
        if (review.expiresAt != null && review.expiresAt <= now) put("$at/expiresAt", "지금보다 뒤여야 합니다")
    }
}

/** [reviewProblems] 를 통과한 검토의 자리. */
fun ClaimPack.keyOf(review: NewReview): EvidenceKey =
    claims.first { it.subject.claimId == review.claimId }.let { it.keyOf(it.evidence[review.evidenceIndex]) }

/**
 * 이 주장을 이어 쓰며 새로 적은 [cited] 에, 직전 회차에서 풀리지 않은 반박 근거를 더한 것. 빠뜨린 근거는 뒤에 붙이고, 반박으로
 * 제출한 근거를 다른 관계로 바꿔 적었으면 되돌린다. 같은 원문 버전의 같은 위치만 같은 근거로 본다.
 */
fun Claim.withRefutations(cited: List<ClaimEvidence>, reviews: Map<EvidenceKey, SourceReview>): List<ClaimEvidence> {
    val refuting = evidence.filter { it.refutes(reviews[keyOf(it)]) }.distinctBy { keyOf(it) }
    val proposed = refuting.filter { it.relation == EvidenceRelation.REFUTES }.map { keyOf(it) }.toSet()
    val present = cited.map { keyOf(it) }.toSet()
    val kept = cited.map {
        if (keyOf(it) in proposed) ClaimEvidence(it.sourceVersionId, it.locator, EvidenceRelation.REFUTES, it.url) else it
    }
    return kept + refuting.filter { keyOf(it) !in present }
}

/**
 * 초안에 쓸 수 있는 주장. 반박으로 적은 근거나 반증으로 검토한 근거가 하나라도 있으면 뺀다. 반박으로 적은 근거는 사람이 반증이
 * 아니라고 검토했어도 뺀다. 그런 주장은 `SUPPORTED` 가 되지 못한다([verify]). 앞 회차에서 풀리지 않은 반박과 함께 빠졌던 주장
 * [omitted] 을 글자 그대로 다시 적은 것도 뺀다. 새 ID 를 받아 그 반박이 이어지지 않는다.
 */
fun ClaimPack.unrefuted(reviews: Collection<SourceReview>, omitted: OmittedRefutations): List<Claim> {
    val refuted = reviews.filter { it.revision == revision && it.finding == EvidenceFinding.REFUTES }.map { it.key }.toSet()
    val returned = omitted.claims.map { it.subject.wording() }.toSet()
    return claims.filter { claim ->
        claim.subject.wording() !in returned &&
            claim.evidence.none { it.relation == EvidenceRelation.REFUTES || claim.keyOf(it) in refuted }
    }
}

private fun ClaimSubject.wording() = Triple(statement, scope, type)

/** 검토한 결과가 반증이거나, 반박으로 제출했는데 사람이 그 위치를 확인하고 반증이 아니라고 하지 않았다. */
private fun ClaimEvidence.refutes(review: SourceReview?): Boolean = when {
    review?.finding == EvidenceFinding.REFUTES -> true
    relation != EvidenceRelation.REFUTES -> false
    else -> review == null || !settles(review.finding, review.locatorConfirmed)
}

/** 사람이 그 위치를 보고 결과를 정했다. */
private fun settles(finding: EvidenceFinding, locatorConfirmed: Boolean) = locatorConfirmed && finding != EvidenceFinding.UNCHECKED

/**
 * 원문 버전마다 원천을 정한다. 서버는 독립된 원자료라고 추측하지 않으므로, 검토하는 원문([needed])의 원천이 없거나 독립 원천으로
 * 처음 세는 원문([counted])인데 [statements] 에 없으면 저장하지 않는다. 원천이 이미 정해졌어도 이 회차의 다른 원문과 견준 적은
 * 없을 수 있다. 주소가 같은 버전은 언제나 한 원천이지만, 새 버전이 옮긴 글로 바뀌었을 수 있어 버전마다 적는다.
 *
 * [addresses] 는 이 회차가 인용한 원문 버전의 주소다. [known] 은 이미 정해진 원천이고, [statements] 가 가리킨 이 회차 밖의
 * 원문도 들어 있다.
 */
fun decideOrigins(
    statements: List<OriginStatement>,
    addresses: Map<UUID, String>,
    known: Map<UUID, UUID>,
    needed: Set<UUID>,
    counted: Set<UUID>,
): OriginDecision {
    val problems = statementProblems(statements, addresses, known.keys).toMutableMap()
    if (problems.isNotEmpty()) return OriginDecision(emptyMap(), problems)
    fun address(version: UUID) = addresses.getValue(version)

    val separate = statements.filter { it.sameOriginAs == null && it.sourceVersionId !in known }
        .associate { address(it.sourceVersionId) to UUID.randomUUID() }
    val shared = mutableMapOf<String, UUID>()
    statements.forEachIndexed { index, statement ->
        val version = statement.sourceVersionId
        val decided = known[version]
        val reason = if (statement.sameOriginAs == null) {
            "이미 다른 원문과 같은 원천으로 정했습니다".takeIf { decided != null && sharesOrigin(version, statements, addresses, known) }
        } else {
            val origin = known[statement.sameOriginAs] ?: separate[addresses[statement.sameOriginAs]]
            when {
                origin == null -> "원천을 정하지 않은 원문입니다. 그 원문도 sources 에 적어야 합니다"
                decided != null -> "이미 정한 원천과 다릅니다".takeIf { decided != origin }
                (separate[address(version)] ?: shared.getOrPut(address(version)) { origin }) != origin ->
                    "주소가 같은 버전을 다른 원천으로 적었습니다"
                else -> null
            }
        }
        if (reason != null) problems["sources/$index/sameOriginAs"] = reason
    }

    val stated = statements.map { it.sourceVersionId }.toSet()
    val origins = (needed + stated).mapNotNull { version ->
        (known[version] ?: separate[address(version)] ?: shared[address(version)])?.let { version to it }
    }.toMap()
    val missing = needed.filter { it !in stated && (it !in known || it in counted) }
    if (missing.isNotEmpty()) problems["sources"] = "원천을 적어야 하는 원문이 있습니다: ${missing.joinToString()}"
    return OriginDecision(origins, problems)
}

/** 이미 정한 원천과 관계없이 틀린 자리. 가리킨 원문이 또 다른 원문을 가리키면 거절하므로 순환도 없다. */
private fun statementProblems(
    statements: List<OriginStatement>,
    addresses: Map<UUID, String>,
    decided: Set<UUID>,
): Map<String, String> = buildMap {
    val pointing = statements.filter { it.sameOriginAs != null }.map { it.sourceVersionId }.toSet()
    val seen = mutableSetOf<UUID>()
    statements.forEachIndexed { index, statement ->
        val at = "sources/$index"
        when {
            statement.sourceVersionId !in addresses -> put("$at/sourceVersionId", "이 회차가 인용한 실제 원문이 아닙니다")
            !seen.add(statement.sourceVersionId) -> put("$at/sourceVersionId", "앞에 적은 원문입니다")
        }
        when (statement.sameOriginAs) {
            null -> Unit
            statement.sourceVersionId -> put("$at/sameOriginAs", "자기 자신입니다")
            !in addresses.keys + decided ->
                put("$at/sameOriginAs", "이 회차가 인용한 실제 원문도, 이 채널에서 원천을 정한 원문도 아닙니다")
            in pointing -> put("$at/sameOriginAs", "그 원문도 다른 원문을 가리킵니다. 따로 된 원자료로 적은 원문을 적어야 합니다")
        }
    }
}

/** 따로 된 원자료로 적은 [version] 과 주소가 다른 원문이 이미 같은 원천이고, 이번에 같다고 적지도 않았다. */
private fun sharesOrigin(
    version: UUID,
    statements: List<OriginStatement>,
    addresses: Map<UUID, String>,
    known: Map<UUID, UUID>,
): Boolean {
    val same = statements.filter { it.sameOriginAs != null && addresses[it.sameOriginAs] == addresses[version] }
        .mapTo(mutableSetOf(addresses[version])) { addresses[it.sourceVersionId] }
    return addresses.any { (other, address) -> address !in same && known[other] == known[version] }
}
