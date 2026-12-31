package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ApprovedEvidence
import foundry.domainlayer.content.application.service.EvidenceDecisions
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.EvidenceDecision
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.evidenceProblems
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.domainlayer.topic.domain.model.Topic
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * 검수한 사람이 보낸 결정. [researchRevision], [subjectHash], [lastDecisionId] 는 검수할 때 본 값이다. [lastDecisionId] 는 주제에
 * 마지막으로 내린 결정이고 없었으면 null 이다. 반려할 때는 보지 않는다.
 *
 * 형식은 부르는 쪽이 검증한다. 회차는 1 이상, 해시는 소문자 16진수 64자, [notes] 는 줄바꿈 말고 제어 문자가 없는
 * 1~2,000자다.
 */
class NewEvidenceDecision(
    val decision: ApprovalDecision,
    val researchRevision: Int,
    val subjectHash: String,
    val lastDecisionId: UUID?,
    val notes: String? = null,
)

/**
 * 가장 최근 회차를 지금 승인할 수 있는지. [problems] 는 승인할 수 없는 이유이고 없으면 비어 있다. 이름은 승인할 때의 422 와 같다.
 * [effective] 는 지금 유효한 승인이다.
 */
class EvidenceApprovalStatus(val problems: Map<String, String>, val effective: EvidenceDecision?)

/**
 * 조사 회차의 근거 승인(ADR-079). 작업, 이벤트를 만들지 않고 주제의 상태도 바꾸지 않는다.
 * worker 도 대본 승인을 볼 때 같은 판정을 쓰므로 역할에 묶지 않는다.
 */
@Service
class EvidenceApprovals(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val topics: TopicReader,
    private val research: ResearchReader,
    private val sealed: SealedResearchReader,
    private val decisions: EvidenceDecisions,
    private val pages: ReadPages,
    private val audit: AuditStore,
    private val clock: Clock = Clock.systemUTC(),
) : ApprovedEvidence {
    /**
     * 주제의 가장 최근 회차에 내린 결정을 기록한다. [respond] 는 그 결정을 받는다. 이미 유효한 승인을 다시 승인하면 새로 쓰지
     * 않고 그 승인을 받는다. 반려는 승인을 거두는 길이라, 승인할 수 없는 회차나 보류하거나 반려한 주제에도 기록한다.
     *
     * 승인할 수 없는 회차면 못 본 반려가 있어도 [UnprocessableRequestException] 이 먼저다. 승인할 수 있는 회차인지 알아야 이미
     * 유효한 승인인지도 알 수 있고, 다시 읽어도 승인할 수 없기 때문이다.
     *
     * @throws ResourceNotFoundException 주제가 없거나 채널의 멤버가 아니다
     * @throws ActionNotAllowedException 승인할 수 있는 역할이 아니다
     * @throws ApprovalStaleException 가장 최근 회차가 아니거나 검수할 때 본 해시가 지금과 다르다. 검수한 뒤 다른 결정이 있었거나
     * 승인하는 사이 원문이 바뀐 때도 같다
     * @throws UnprocessableRequestException 승인할 수 없는 회차이거나, 보류하거나 반려한 주제를 승인하려 했다
     */
    @Transactional
    fun decide(
        actor: Actor,
        topicId: UUID,
        reviewed: NewEvidenceDecision,
        request: IdempotentRequest,
        traceId: String,
        respond: (EvidenceDecision) -> StoredResponse,
    ): StoredResponse {
        val channelId = topics.get(actor, topicId).channelId
        access.require(actor, channelId, ChannelAction.APPROVE_EVIDENCE)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            // 새 회차를 저장하는 쪽도 주제를 먼저 잠근다
            val topic = topics.lock(channelId, topicId) ?: throw ResourceNotFoundException()
            // 같은 키의 앞 요청이나 위의 잠금을 기다리는 사이 권한이 회수됐으면 저장하지 않고 주제의 상태도 알리지 않는다
            access.require(actor, channelId, ChannelAction.APPROVE_EVIDENCE)
            val latest = findLatest(channelId, topicId, reviewed.researchRevision, reviewed.subjectHash)
                ?: throw ApprovalStaleException()
            val decided = when (reviewed.decision) {
                ApprovalDecision.APPROVE -> approve(actor, topic, latest, reviewed, traceId)
                ApprovalDecision.REJECT -> append(actor, latest, reviewed, traceId)
            }
            respond(decided)
        }
    }

    /**
     * [researchRevision] 회차의 지금 유효한 승인. 없거나 주제의 가장 최근 회차가 그 회차가 아니면 null. 한 번 무효가 된 승인은
     * 다시 나오지 않는다.
     *
     * 잠그지 않아 읽은 직후에 무효가 될 수 있다. 외부 요청을 보내기 직전에 다시 부른다. 권한, 주제의 보류와 반려, 채널의 보관은
     * 보지 않으므로 부르는 쪽이 확인한다.
     */
    fun findEffective(channelId: UUID, topicId: UUID, researchRevision: Int): EvidenceDecision? {
        val last = decisions.findLatest(channelId, topicId) ?: return null
        val latest = findLatest(channelId, topicId, researchRevision, last.subjectHash) ?: return null
        return last.takeIf { it.isEffective(latest) }
    }

    /**
     * 조회가 검수할 사람에게 보이는 판정. [decide] 와 [findEffective] 가 쓰는 규칙 그대로다. [latest] 는 [topic] 의 가장 최근
     * 회차이고 [last] 는 주제에 마지막으로 내린 결정이다. 아무것도 잠그지 않고 채널의 보관은 보지 않는다.
     */
    fun status(topic: Topic, latest: SealedResearch, last: EvidenceDecision?, now: Instant): EvidenceApprovalStatus {
        // isEffective 와 같은 순서로 본다
        val problems = problems(latest, now)
        val effective = last?.takeIf { problems.isEmpty() && it.stillApproves(latest) }
        return EvidenceApprovalStatus(topic.closedProblems() + problems, effective)
    }

    override fun findEffectiveId(channelId: UUID, topicId: UUID, researchRevision: Int): UUID? =
        findEffective(channelId, topicId, researchRevision)?.id

    private fun approve(
        actor: Actor, topic: Topic, latest: SealedResearch, reviewed: NewEvidenceDecision, traceId: String,
    ): EvidenceDecision {
        topic.requireOpen()
        val problems = problems(latest)
        if (problems.isNotEmpty()) throw UnprocessableRequestException(problems.first(MAX_RESEARCH_PROBLEMS))
        val last = decisions.findLatest(topic.channelId, topic.id)
        if (last != null && last.stillApproves(latest)) return last
        // 검수한 뒤에 내린 반려를 모르고 덮지 않는다
        if (last?.id != reviewed.lastDecisionId) throw ApprovalStaleException()
        val saved = append(actor, latest, reviewed, traceId)
        // 결정의 시각은 이 트랜잭션을 시작한 때다. 그 뒤에 본문이 바뀌었으면 돌아왔더라도 저장하자마자 무효다
        if (!saved.isEffective(latest)) throw ApprovalStaleException()
        return saved
    }

    private fun append(actor: Actor, latest: SealedResearch, reviewed: NewEvidenceDecision, traceId: String): EvidenceDecision {
        val (channelId, topicId, number) = latest.pack.revision
        val saved = decisions.append(
            channelId, topicId, number, latest.subjectHash, reviewed.decision, reviewed.notes, actor.userId, traceId,
        )
        val action = when (reviewed.decision) {
            ApprovalDecision.APPROVE -> "EVIDENCE_APPROVED"
            ApprovalDecision.REJECT -> "EVIDENCE_REJECTED"
        }
        audit.record(
            AuditEvent(
                actor.userId, channelId, action, "TOPIC", topicId, traceId,
                mapOf(
                    "approvalId" to "${saved.id}", "researchRevision" to "$number",
                    "omittedRefutationCount" to "${latest.omittedRefutations.total}",
                ),
            ),
        )
        return saved
    }

    /** [number] 가 가장 최근 회차이고 지금 계산한 해시가 [subjectHash] 일 때만 읽는다. */
    private fun findLatest(channelId: UUID, topicId: UUID, number: Int, subjectHash: String): SealedResearch? {
        if (research.latestRevision(channelId, topicId) != number) return null
        return sealed.find(ResearchRevision(channelId, topicId, number))?.takeIf { it.subjectHash == subjectHash }
    }

    private fun problems(latest: SealedResearch, now: Instant = clock.instant()): Map<String, String> = latest.run {
        val current = pages.findCurrent(pack.revision.channelId, addresses())
        pack.evidenceProblems(reviews, omittedRefutations, current, now)
    }

    /**
     * 순서를 바꾸지 않는다. [problems] 는 지금의 버전만 보아 본문이 돌아오면 다시 비지만 [stillApproves] 는 한 번 어긋나면 그대로다.
     * [stillApproves] 를 먼저 읽으면 두 조회 사이에 돌아온 본문을 놓친다.
     */
    private fun EvidenceDecision.isEffective(latest: SealedResearch): Boolean =
        problems(latest).isEmpty() && stillApproves(latest)

    /** 이 결정이 [latest] 의 승인이고, 결정한 뒤 검토한 원문의 본문이 바뀐 적이 없다. 바뀌었다가 돌아온 것도 바뀐 것이다. */
    private fun EvidenceDecision.stillApproves(latest: SealedResearch): Boolean =
        decision == ApprovalDecision.APPROVE && researchRevision == latest.pack.revision.researchRevision &&
            subjectHash == latest.subjectHash &&
            pages.findSeenSince(latest.pack.revision.channelId, latest.addresses(), decidedAt).none { it.value.size > 1 }

    private fun SealedResearch.addresses(): Set<WebUrl> = reviews.mapTo(mutableSetOf()) { it.source.url }
}
