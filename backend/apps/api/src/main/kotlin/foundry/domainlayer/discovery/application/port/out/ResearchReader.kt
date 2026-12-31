package foundry.domainlayer.discovery.application.port.out

import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.search.domain.model.PageProvider
import java.time.Instant
import java.util.UUID

/** 저장된 원문 버전의 설명. 본문은 읽지 않는다. */
class SourcePage(val url: String, val provider: PageProvider, val versionNo: Int, val fetchedAt: Instant)

interface ResearchReader {
    /** 봉인된 회차 중 가장 큰 번호. 조사한 적이 없으면 null. */
    fun latestRevision(channelId: UUID, topicId: UUID): Int?

    /** 회차가 인용한 모든 원문 버전. 키는 원문 버전의 ID 다. */
    fun findPages(revision: ResearchRevision): Map<UUID, SourcePage>
}
