package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.service.EvidenceDecisions
import foundry.domainlayer.content.domain.model.EvidenceDecision
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.SourcePage
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.OmittedRefutations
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

/** [research] 가 null 이면 조사한 적이 없다. [lastDecision] 은 이 주제에 마지막으로 내린 근거 결정이고 지금도 유효하다는 뜻은 아니다. */
class TopicResearch(
    val topicId: UUID,
    val latestRevision: Int?,
    val lastDecision: EvidenceDecision?,
    val research: CheckedResearch?,
)

/**
 * [checkedAt] 에 판정한 회차. 만료가 있어 같은 회차도 다음 조회에서 달라질 수 있다.
 * [omittedRefutations] 는 사람에게 보여 주기만 하고 주장의 상태에는 쓰지 않는다.
 * [subjectHash] 는 이 회차에 결정할 때 보낼 값이다. [approval] 은 지난 회차면 판정하지 않아 null 이다.
 */
class CheckedResearch(
    val researchRevision: Int,
    val checkedAt: Instant,
    val claims: List<CheckedClaim>,
    val omittedRefutations: OmittedRefutations,
    val subjectHash: String,
    val approval: EvidenceApprovalStatus?,
)

class CheckedClaim(val subject: ClaimSubject, val status: VerificationStatus, val evidence: List<CheckedEvidence>)

/** [review] 가 null 이면 이 위치를 검토한 기록이 없다. */
class CheckedEvidence(val item: ClaimEvidence, val page: SourcePage, val review: SourceReview?)

/** 조회와 판정만 한다. 승인이나 제작 상태를 바꾸지 않는다. */
@Service
class TopicResearchService(
    private val topics: TopicReader,
    private val research: ResearchReader,
    private val sealed: SealedResearchReader,
    private val decisions: EvidenceDecisions,
    private val approvals: EvidenceApprovals,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** [revisionNo] 가 null 이면 가장 최근 회차. 봉인된 회차는 바뀌지 않으므로 나눠 읽어도 섞이지 않는다. */
    fun get(actor: Actor, topicId: UUID, revisionNo: Int?): TopicResearch {
        val topic = topics.get(actor, topicId)
        // 회차보다 먼저 읽는다. 마지막 결정의 회차가 함께 답하는 최근 회차보다 뒤일 수 없다
        val last = decisions.findLatest(topic.channelId, topicId)
        val latest = research.latestRevision(topic.channelId, topicId)
        val number = revisionNo ?: latest ?: return TopicResearch(topicId, latestRevision = null, lastDecision = null, research = null)
        // 최근 번호를 읽은 뒤에 봉인된 회차는 다음 조회부터 보인다
        if (latest == null || number > latest) throw ResourceNotFoundException()
        val found = sealed.find(ResearchRevision(topic.channelId, topicId, number)) ?: throw ResourceNotFoundException()
        val now = clock.instant()
        // 승인은 최근 회차에만 한다. 지난 회차를 볼 때는 원문의 읽기 기록까지 찾지 않는다
        val approval = if (number == latest) approvals.status(topic, found, last, now) else null
        return TopicResearch(topicId, latest, last, check(found, approval, now))
    }

    private fun check(sealed: SealedResearch, approval: EvidenceApprovalStatus?, now: Instant): CheckedResearch {
        val pack = sealed.pack
        val pages = research.findPages(pack.revision)
        val byKey = sealed.reviews.associateBy { it.key }
        val claims = pack.claims.zip(pack.verify(sealed.reviews, now).claims) { claim, verdict ->
            val evidence = claim.evidence.map {
                CheckedEvidence(it, pages.getValue(it.sourceVersionId), byKey[claim.keyOf(it)])
            }
            CheckedClaim(claim.subject, verdict.status, evidence)
        }
        return CheckedResearch(
            pack.revision.researchRevision, now, claims, sealed.omittedRefutations, sealed.subjectHash, approval,
        )
    }
}
