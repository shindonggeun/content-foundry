package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.hash.stableHash
import java.time.Instant
import java.util.UUID

/**
 * 반박 근거가 있었지만 뒤의 회차에 없는 주장. [researchRevision] 은 이 주장이 마지막으로 있던 회차이고,
 * [refutingEvidenceCount] 는 그 회차에서 반증으로 검토했거나, 반박으로 제출하고 아직 검토가 풀지 않은 원문 위치의 수다.
 * [confirmed] 면 그 가운데 사람이 반증으로 검토한 것이 있다.
 */
class OmittedRefutation(
    val researchRevision: Int,
    val subject: ClaimSubject,
    val refutingEvidenceCount: Int,
    val confirmed: Boolean,
)

/** [total] 은 [claims] 에 담지 못한 것까지 센 수다. */
class OmittedRefutations(val total: Int, val claims: List<OmittedRefutation>)

/**
 * 근거 승인이 묶이는 해시 `approval-evidence-v1`(ADR-079). 규칙을 바꾸면 접두어를 올린다. 그러면 저장된 승인은 모두 무효가 된다.
 *
 * [reviews] 와 [omitted] 는 이 회차로 DB 에서 읽은 것이다. 만료 시각은 저장할 때 마이크로초로 잘리므로 저장하기 전의 값으로는
 * 다른 해시가 나온다. 회차 번호를 넣어, 내용이 같은 다음 회차도 다시 승인한다. 빠진 반박은 회차, 주장 ID 의 글자 순으로 넣는다.
 *
 * 판정과 조회 시각은 시간이 지나면 바뀌고, 파일 연결은 조회 응답에 없어 승인하는 사람이 보지 못하므로 받지 않는다. 없는 값은
 * 이름째 뺀다.
 */
fun ClaimPack.evidenceSubjectHash(reviews: Collection<SourceReview>, omitted: OmittedRefutations): String {
    val byKey = reviews.associateBy { it.key }
    val parts = buildList {
        add("approval-evidence-v1")
        field("topicId", revision.topicId)
        field("researchRevision", revision.researchRevision)
        field("claims", claims.size)
        for (claim in claims) {
            addSubject(claim.subject)
            field("statement", claim.subject.statement)
            field("scope", claim.subject.scope)
            field("type", claim.subject.type)
            field("evidence", claim.evidence.size)
            for (item in claim.evidence) {
                field("sourceVersionId", item.sourceVersionId)
                field("locator", item.locator)
                field("relation", item.relation)
                field("url", item.url)
                byKey[claim.keyOf(item)]?.let { addReview(it) }
            }
        }
        field("omitted", omitted.total)
        for (gone in omitted.claims.sortedWith(compareBy({ it.researchRevision }, { "${it.subject.claimId}" }))) {
            field("researchRevision", gone.researchRevision)
            addSubject(gone.subject)
            field("refutingEvidenceCount", gone.refutingEvidenceCount)
            field("confirmed", gone.confirmed)
        }
    }
    return stableHash(*parts.toTypedArray())
}

private fun MutableList<String>.addSubject(subject: ClaimSubject) {
    field("claimId", subject.claimId)
    field("claimVersion", subject.version)
}

private fun MutableList<String>.addReview(review: SourceReview) {
    field("finding", review.finding)
    field("locatorConfirmed", review.locatorConfirmed)
    field("rightsConfirmed", review.rightsConfirmed)
    field("expiresAt", review.expiresAt)
    field("originId", review.source.originId)
    field("superseded", review.source.superseded)
}

private fun MutableList<String>.field(name: String, value: Any?) {
    if (value != null) addAll(listOf(name, "$value"))
}

/**
 * 이 회차를 승인할 수 없는 이유. 문제가 없으면 비어 있다. 이름은 `claims/0` 처럼 앞의 `/` 를 뺀 JSON Pointer 다.
 * 승인할 때와, 승인한 뒤에 지금도 유효한지 볼 때 함께 쓴다.
 *
 * 사실 주장은 모두 `SUPPORTED` 여야 한다. 다른 유형은 `SUPPORTED` 가 될 수 없어 상태를 보지 않지만, 반증으로 검토한 근거가 남아
 * 있으면 막는다. 그 반증이 만료되거나 교체돼 `CONTRADICTED` 가 풀려도 같다. [omitted] 에 담지 못한 반박이 있으면 승인하는 사람이
 * 다 볼 수 없어 막는다.
 *
 * [current] 는 아래의 [verify] 와 같다.
 */
fun ClaimPack.evidenceProblems(
    reviews: Collection<SourceReview>,
    omitted: OmittedRefutations,
    current: Map<WebUrl, UUID>,
    now: Instant,
): Map<String, String> = buildMap {
    val refuting = reviews.filter { it.finding == EvidenceFinding.REFUTES }.map { it.key }.toSet()
    verify(reviews, current, now).claims.forEachIndexed { index, verdict ->
        val claim = claims[index]
        if (claim.subject.type == ClaimType.FACT && verdict.status != VerificationStatus.SUPPORTED) {
            put("claims/$index", "근거로 확인되지 않은 사실 주장입니다(${verdict.status})")
        } else if (claim.evidence.any { claim.keyOf(it) in refuting }) {
            put("claims/$index", "반증으로 검토한 근거가 있는 주장입니다")
        }
    }
    if (omitted.total > omitted.claims.size) {
        put("omittedRefutations", "빠진 반박 ${omitted.total}개 가운데 ${omitted.claims.size}개만 볼 수 있습니다")
    }
}

/**
 * 봉인한 뒤의 교체까지 본 판정. 회차에 고정된 교체 여부는 봉인할 때의 값이다. [current] 는 이 채널이 검토한 주소를 가장 최근에
 * 읽은 원문 버전(`ReadPages.findCurrent`)이고, 주소가 없으면 교체된 것으로 본다.
 */
fun ClaimPack.verify(reviews: Collection<SourceReview>, current: Map<WebUrl, UUID>, now: Instant): PackVerdict =
    verify(reviews.map { it.replacedSince(current) }, now)

private fun SourceReview.replacedSince(current: Map<WebUrl, UUID>): SourceReview {
    val replaced = source.superseded || current[source.url] != key.sourceVersionId
    return SourceReview(revision, key, source.copy(superseded = replaced), locatorConfirmed, rightsConfirmed, expiresAt, finding)
}
