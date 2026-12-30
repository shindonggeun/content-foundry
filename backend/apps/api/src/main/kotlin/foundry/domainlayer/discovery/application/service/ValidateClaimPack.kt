package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.application.port.out.ClaimPackReader
import foundry.domainlayer.discovery.application.port.out.EvidenceReviewReader
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.PackVerdict
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.verify
import java.time.Instant

/** 조회와 판정만 수행한다. 승인이나 제작 상태를 바꾸지 않는다. */
class ValidateClaimPack(private val packs: ClaimPackReader, private val reviews: EvidenceReviewReader) {
    fun validate(revision: ResearchRevision, now: Instant): PackVerdict? {
        val pack = packs.find(revision)?.takeIf { it.revision == revision } ?: return null
        val keys = buildSet {
            for (claim in pack.claims) {
                claim.evidence.forEach { add(EvidenceKey(claim.subject, it.sourceVersionId, it.locator)) }
            }
        }
        val found = if (keys.isEmpty()) emptyList() else reviews.find(revision, keys)
        return pack.verify(found, now)
    }
}
