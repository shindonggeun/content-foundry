package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.application.port.out.ClaimEvidenceAsset
import foundry.domainlayer.discovery.application.port.out.ClaimEvidenceAssetReader
import foundry.domainlayer.discovery.application.port.out.ClaimPackReader
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.application.port.out.EvidenceReviewReader
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.domainlayer.topic.domain.model.Topic
import foundry.global.error.UnprocessableRequestException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 주제의 최근 조사 회차와 그 검토, 파일 연결. [pack] 이 null 이면 조사한 적이 없다. */
class LatestResearch(
    val topic: Topic,
    val pack: ClaimPack?,
    val reviews: Map<EvidenceKey, SourceReview>,
    val assets: List<ClaimEvidenceAsset>,
) {
    val number: Int get() = pack?.revision?.researchRevision ?: 0
}

/** 보류하거나 반려한 주제면 그 이유. 아니면 비어 있다. */
internal fun Topic.closedProblems(): Map<String, String> =
    if (status.allowsContent) emptyMap() else mapOf("topicId" to "보류하거나 반려한 주제입니다")

/** @throws UnprocessableRequestException 보류하거나 반려한 주제다 */
internal fun Topic.requireOpen() {
    closedProblems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
}

/**
 * 주제의 다음 조사 회차를 만드는 규칙(ADR-074). 답변을 저장할 때와 검토를 저장할 때 함께 쓴다.
 * 봉인된 회차는 고치지 않는다. 권한, 멱등, 감사는 부르는 쪽이 같은 트랜잭션에서 한다.
 */
@Service
class ResearchRevisions(
    private val topics: TopicReader,
    private val research: ResearchReader,
    private val packs: ClaimPackReader,
    private val reviews: EvidenceReviewReader,
    private val assets: ClaimEvidenceAssetReader,
    private val writer: ClaimPackWriter,
    private val pages: ReadPages,
) {
    /** 이 채널의 주제가 아니면 null. 잠근 뒤에 [latest] 를 읽어야 동시에 저장한 회차의 번호가 겹치거나 비지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lock(channelId: UUID, topicId: UUID): Topic? = topics.lock(channelId, topicId)

    /**
     * [topic] 은 [lock] 이 답한 주제다.
     *
     * @throws UnprocessableRequestException 보류하거나 반려한 주제다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun latest(topic: Topic): LatestResearch {
        topic.requireOpen()
        val number = research.latestRevision(topic.channelId, topic.id)
            ?: return LatestResearch(topic, null, emptyMap(), emptyList())
        val pack = checkNotNull(packs.find(ResearchRevision(topic.channelId, topic.id, number)))
        val found = reviews.find(pack.revision, pack.evidenceKeys())
        return LatestResearch(topic, pack, found.associateBy { it.key }, assets.findAssets(pack.revision))
    }

    /**
     * [claims] 로 다음 회차를 저장한다. 주장, 원문 버전, 위치가 모두 같은 근거의 검토와 파일 연결은 [latest] 에서 이어 가고,
     * [reviewed] 에 같은 근거의 검토가 있으면 그것을 쓴다. 원천은 이미 저장돼 있어야 한다. 교체 여부는 받은 값을 쓰지 않고
     * 지금 다시 정한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun append(latest: LatestResearch, claims: List<Claim>, reviewed: List<SourceReview> = emptyList()): ClaimPack {
        val pack = ClaimPack(ResearchRevision(latest.topic.channelId, latest.topic.id, latest.number + 1), claims)
        val cited = pack.evidenceKeys()
        val merged = (latest.reviews.filterKeys { it in cited } + reviewed.associateBy { it.key }).values
        val current = pages.findCurrent(latest.topic.channelId, merged.map { it.source.url }.toSet())
        val next = merged.map { it.inRevision(pack.revision, superseded = current[it.source.url] != it.key.sourceVersionId) }
        writer.save(pack, next, latest.assetsIn(claims))
        return pack
    }

    private fun SourceReview.inRevision(revision: ResearchRevision, superseded: Boolean) = SourceReview(
        revision, key, source.copy(superseded = superseded), locatorConfirmed, rightsConfirmed, expiresAt, finding,
    )

    /** 순서가 바뀐 [claims] 에서 같은 근거를 찾아 파일을 새 연결로 옮긴다. 같은 위치를 여러 번 인용했으면 순번이 같은 것이 먼저다. */
    private fun LatestResearch.assetsIn(claims: List<Claim>): List<ClaimEvidenceAsset> = assets.mapNotNull { link ->
        val before = checkNotNull(pack).claims[link.claimPosition - 1]
        val key = before.keyOf(before.evidence[link.evidencePosition - 1])
        val claimAt = claims.indexOfFirst { it.subject == before.subject }
        val cited = claims.getOrNull(claimAt)?.let { claim -> claim.evidence.map(claim::keyOf) }.orEmpty()
        val evidenceAt = (link.evidencePosition - 1).takeIf { cited.getOrNull(it) == key } ?: cited.indexOf(key)
        if (evidenceAt < 0) null
        else ClaimEvidenceAsset(UUID.randomUUID(), claimAt + 1, evidenceAt + 1, link.assetId)
    }.distinctBy { Triple(it.claimPosition, it.evidencePosition, it.assetId) }
}
