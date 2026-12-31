package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.discovery.application.port.out.ClaimPackReader
import foundry.domainlayer.discovery.application.port.out.EvidenceReviewReader
import foundry.domainlayer.discovery.application.port.out.OmittedRefutations
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.SourcePage
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.domainlayer.discovery.domain.model.verify
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.util.UUID

private const val MAX_OMITTED = 200

/** [research] 가 null 이면 조사한 적이 없다. */
class TopicResearch(val topicId: UUID, val latestRevision: Int?, val research: CheckedResearch?)

/**
 * [checkedAt] 에 판정한 회차. 만료가 있어 같은 회차도 다음 조회에서 달라질 수 있다.
 * [omittedRefutations] 는 사람에게 보여 주기만 하고 판정에는 쓰지 않는다.
 */
class CheckedResearch(
    val researchRevision: Int,
    val checkedAt: Instant,
    val claims: List<CheckedClaim>,
    val omittedRefutations: OmittedRefutations,
)

class CheckedClaim(val subject: ClaimSubject, val status: VerificationStatus, val evidence: List<CheckedEvidence>)

/** [review] 가 null 이면 이 위치를 검토한 기록이 없다. */
class CheckedEvidence(val item: ClaimEvidence, val page: SourcePage, val review: SourceReview?)

/** 조회와 판정만 한다. 승인이나 제작 상태를 바꾸지 않는다. */
@Service
class TopicResearchService(
    private val topics: TopicReader,
    private val research: ResearchReader,
    private val packs: ClaimPackReader,
    private val reviews: EvidenceReviewReader,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** [revisionNo] 가 null 이면 가장 최근 회차. 봉인된 회차는 바뀌지 않으므로 나눠 읽어도 섞이지 않는다. */
    fun get(actor: Actor, topicId: UUID, revisionNo: Int?): TopicResearch {
        val topic = topics.get(actor, topicId)
        val latest = research.latestRevision(topic.channelId, topicId)
        val number = revisionNo ?: latest ?: return TopicResearch(topicId, latestRevision = null, research = null)
        // 최근 번호를 읽은 뒤에 봉인된 회차는 다음 조회부터 보인다
        if (latest == null || number > latest) throw ResourceNotFoundException()
        val pack = packs.find(ResearchRevision(topic.channelId, topicId, number)) ?: throw ResourceNotFoundException()
        return TopicResearch(topicId, latest, check(pack))
    }

    private fun check(pack: ClaimPack): CheckedResearch {
        val keys = pack.evidenceKeys()
        val found = if (keys.isEmpty()) emptyList() else reviews.find(pack.revision, keys)
        val pages = if (keys.isEmpty()) emptyMap() else research.findPages(pack.revision)
        val byKey = found.associateBy { it.key }
        val now = clock.instant()
        val claims = pack.claims.zip(pack.verify(found, now).claims) { claim, verdict ->
            val evidence = claim.evidence.map {
                CheckedEvidence(it, pages.getValue(it.sourceVersionId), byKey[claim.keyOf(it)])
            }
            CheckedClaim(claim.subject, verdict.status, evidence)
        }
        val omitted = research.findOmittedRefutations(pack.revision, MAX_OMITTED)
        return CheckedResearch(pack.revision.researchRevision, now, claims, omitted)
    }
}
