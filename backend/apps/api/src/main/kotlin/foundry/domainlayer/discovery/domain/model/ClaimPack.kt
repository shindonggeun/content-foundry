package foundry.domainlayer.discovery.domain.model

import java.util.UUID

/** 채널은 인증된 호출자가 주며 claim-pack v1 본문에서 읽지 않는다. */
data class ResearchRevision(val channelId: UUID, val topicId: UUID, val researchRevision: Int) {
    init {
        require(researchRevision > 0)
    }
}

enum class ClaimType { FACT, QUESTION, OPINION, ASSUMPTION, ANALOGY }
enum class EvidenceRelation { SUPPORTS, REFUTES, CONTEXT }
enum class VerificationStatus { UNVERIFIED, SUPPORTED, PARTIAL, CONTRADICTED, INSUFFICIENT, UNAVAILABLE, STALE }

/** 원문 검토가 적용된 문구와 범위까지 대조한다. 같은 ID로 문장을 바꿔 검토 결과를 재사용할 수 없다. */
data class ClaimSubject(val claimId: UUID, val version: Int, val statement: String, val scope: String, val type: ClaimType) {
    init {
        require(version > 0)
        require(statement.fits(2000) && scope.fits(1000))
    }

    override fun toString() = "ClaimSubject(claimId=$claimId, version=$version)"
}

class ClaimEvidence(
    val sourceVersionId: UUID,
    val locator: String,
    val relation: EvidenceRelation,
    val url: String? = null,
) {
    init {
        require(locator.fits(1000))
        require(url == null || (url.length <= 2048 && URL.matches(url)))
    }

    private companion object {
        val URL = Regex("https?://[A-Za-z0-9._-]+(:[0-9]{1,5})?([/?#][!-~]*)?")
    }
}

/** 외부에서 받은 verificationStatus는 검증 입력으로 쓰지 않는다. */
class Claim(val subject: ClaimSubject, evidence: List<ClaimEvidence>) {
    val evidence: List<ClaimEvidence> = java.util.List.copyOf(evidence)

    init {
        require(evidence.size <= 50)
    }

    fun keyOf(item: ClaimEvidence) = EvidenceKey(subject, item.sourceVersionId, item.locator)
}

class ClaimPack(val revision: ResearchRevision, claims: List<Claim>) {
    val claims: List<Claim> = java.util.List.copyOf(claims)

    init {
        require(claims.size in 1..200)
        require(claims.map { it.subject.claimId }.toSet().size == claims.size) { "묶음 안에 중복된 주장 ID가 있습니다" }
    }

    /** 원문 검토를 찾을 키. 같은 위치를 여러 번 인용해도 하나다. */
    fun evidenceKeys(): Set<EvidenceKey> =
        claims.flatMapTo(mutableSetOf()) { claim -> claim.evidence.map { claim.keyOf(it) } }
}

private fun String.fits(limit: Int) = isNotBlank() && codePointCount(0, length) <= limit
