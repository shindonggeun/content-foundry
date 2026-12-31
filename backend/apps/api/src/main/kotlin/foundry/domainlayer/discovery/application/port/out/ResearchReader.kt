package foundry.domainlayer.discovery.application.port.out

import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.search.domain.model.PageProvider
import java.time.Instant
import java.util.UUID

/** 저장된 원문 버전의 설명. 본문은 읽지 않는다. */
class SourcePage(val url: String, val provider: PageProvider, val versionNo: Int, val fetchedAt: Instant)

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

interface ResearchReader {
    /** 봉인된 회차 중 가장 큰 번호. 조사한 적이 없으면 null. */
    fun latestRevision(channelId: UUID, topicId: UUID): Int?

    /** 회차가 인용한 모든 원문 버전. 키는 원문 버전의 ID 다. */
    fun findPages(revision: ResearchRevision): Map<UUID, SourcePage>

    /**
     * [revision] 보다 앞선 회차에서 풀리지 않은 반박 근거와 함께 빠져 [revision] 에는 같은 ID 가 없는 주장.
     * 사람이 확인한 반증이 먼저이고, 그 안에서 최근까지 있던 것부터 [limit] 개다.
     */
    fun findOmittedRefutations(revision: ResearchRevision, limit: Int): OmittedRefutations
}
