package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.SourceOriginStore
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.NewReview
import foundry.domainlayer.discovery.domain.model.OriginStatement
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.SourceVersion
import foundry.domainlayer.discovery.domain.model.decideOrigins
import foundry.domainlayer.discovery.domain.model.keyOf
import foundry.domainlayer.discovery.domain.model.reviewProblems
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/** 사람이 [researchRevision] 회차를 보고 적은 검토와, 그 원문들의 원천. */
class ResearchReview(val researchRevision: Int, val sources: List<OriginStatement>, val reviews: List<NewReview>)

/**
 * 사람이 원문을 보고 검토한 결과를 다음 조사 회차로 저장한다(ADR-074). 검토한 회차는 고치지 않는다.
 * 작업, 이벤트, 승인을 만들지 않고 주제의 상태도 바꾸지 않는다. 모든 주장이 확인돼도 근거 묶음의 승인은 아니다.
 */
@Service
@Profile("api")
class ResearchReviewService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val topics: TopicReader,
    private val revisions: ResearchRevisions,
    private val research: ResearchReader,
    private val origins: SourceOriginStore,
    private val audit: AuditStore,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * [respond] 는 새로 만든 회차를 받는다.
     *
     * @throws ResourceNotFoundException 주제가 없거나 채널의 멤버가 아니다
     * @throws ActionNotAllowedException 검토할 수 있는 역할이 아니다
     * @throws VersionConflictException 그 사이 새 회차가 생겼거나 조사한 적이 없다
     * @throws UnprocessableRequestException 보류하거나 반려한 주제이거나, 검토나 원천을 이 회차에 붙일 수 없다
     */
    @Transactional
    fun save(
        actor: Actor,
        topicId: UUID,
        review: ResearchReview,
        request: IdempotentRequest,
        traceId: String,
        respond: (ResearchRevision) -> StoredResponse,
    ): StoredResponse {
        val channelId = topics.get(actor, topicId).channelId
        access.require(actor, channelId, ChannelAction.REVIEW_EVIDENCE)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val saved = append(actor, channelId, topicId, review)
            audit.record(
                AuditEvent(
                    actor.userId, channelId, "RESEARCH_REVIEWED", "TOPIC", topicId, traceId,
                    mapOf(
                        "researchRevision" to saved.researchRevision.toString(),
                        "reviewCount" to review.reviews.size.toString(),
                        "sourceCount" to review.sources.size.toString(),
                    ),
                ),
            )
            respond(saved)
        }
    }

    private fun append(actor: Actor, channelId: UUID, topicId: UUID, review: ResearchReview): ResearchRevision {
        val topic = revisions.lock(channelId, topicId) ?: throw ResourceNotFoundException()
        origins.lock(channelId)
        // 같은 키의 앞 요청이나 위의 잠금을 기다리는 사이 권한이 회수됐으면 저장하지 않고 주제의 상태도 알리지 않는다
        access.require(actor, channelId, ChannelAction.REVIEW_EVIDENCE)
        val latest = revisions.latest(topic)
        val pack = latest.pack?.takeIf { latest.number == review.researchRevision } ?: throw VersionConflictException()
        return revisions.append(latest, pack.claims, reviewed(pack, latest.reviews, review)).revision
    }

    /** 검토를 붙일 근거를 찾고 원문의 원천을 정해 넣는다. [saved] 는 이 회차에 이미 있는 검토다. */
    private fun reviewed(pack: ClaimPack, saved: Map<EvidenceKey, SourceReview>, review: ResearchReview): List<SourceReview> {
        val pages = research.findPages(pack.revision).filterValues { it.provider == PageProvider.HTTP }
        pack.reviewProblems(review.reviews, pages.keys, saved, clock.instant()).refuse()

        val channelId = pack.revision.channelId
        val byKey = review.reviews.associateBy { pack.keyOf(it) }
        val decision = decideOrigins(
            review.sources,
            addresses = pages.mapValues { it.value.url },
            known = origins.find(channelId, pages.keys + review.sources.mapNotNull { it.sameOriginAs }),
            needed = byKey.sources(),
            counted = byKey.filterValues { it.finding == EvidenceFinding.DIRECT }.sources() -
                saved.filterValues { it.finding == EvidenceFinding.DIRECT }.sources(),
        )
        decision.problems.refuse()
        origins.add(channelId, decision.origins)
        return byKey.map { (key, it) ->
            val url = checkNotNull(WebUrl.parse(pages.getValue(key.sourceVersionId).url)) { "Invalid saved HTTP page URL" }
            val origin = decision.origins.getValue(key.sourceVersionId)
            SourceReview(
                // 회차와 교체 여부는 저장할 때 다시 정한다
                pack.revision, key, SourceVersion(PageProvider.HTTP, url, origin, superseded = false),
                it.locatorConfirmed, it.rightsConfirmed, it.expiresAt, it.finding,
            )
        }
    }

    private fun Map<EvidenceKey, *>.sources(): Set<UUID> = keys.mapTo(mutableSetOf()) { it.sourceVersionId }

    private fun Map<String, String>.refuse() {
        if (isNotEmpty()) throw UnprocessableRequestException(first(MAX_RESEARCH_PROBLEMS))
    }
}
