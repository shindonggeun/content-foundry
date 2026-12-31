package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.application.port.out.ClaimPackReader
import foundry.domainlayer.discovery.application.port.out.EvidenceReviewReader
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.OmittedRefutations
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.evidenceSubjectHash
import foundry.domainlayer.search.domain.model.WebUrl
import org.springframework.stereotype.Service

/** 다 보여 줄 수 있는 빠진 반박의 수. 넘으면 근거를 승인할 수 없다(ADR-079). */
private const val MAX_OMITTED = 200

/** 봉인한 회차를 DB 에서 읽은 것. 회차가 불변이라 언제 읽어도 [subjectHash] 가 같다. */
class SealedResearch(val pack: ClaimPack, val reviews: Collection<SourceReview>, val omittedRefutations: OmittedRefutations) {
    /** 근거 승인이 묶이는 해시. */
    val subjectHash: String by lazy { pack.evidenceSubjectHash(reviews, omittedRefutations) }

    /** 검토한 원문의 주소. 봉인한 뒤 교체됐는지 `ReadPages` 에 물을 때 쓴다. */
    fun addresses(): Set<WebUrl> = reviews.mapTo(mutableSetOf()) { it.source.url }
}

/** 조회, 근거 승인, 유효 판정이 모두 이것으로 회차를 읽는다. 읽는 범위가 다르면 사람이 본 것과 승인한 것이 어긋난다. */
@Service
class SealedResearchReader(
    private val packs: ClaimPackReader,
    private val reviews: EvidenceReviewReader,
    private val research: ResearchReader,
) {
    /** 봉인하지 않았거나 없는 회차면 null. */
    fun find(revision: ResearchRevision): SealedResearch? {
        val pack = packs.find(revision) ?: return null
        return SealedResearch(
            pack, reviews.find(revision, pack.evidenceKeys()), research.findOmittedRefutations(revision, MAX_OMITTED),
        )
    }
}
