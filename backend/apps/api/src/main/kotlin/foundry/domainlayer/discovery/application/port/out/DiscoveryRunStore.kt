package foundry.domainlayer.discovery.application.port.out

import foundry.domainlayer.discovery.domain.model.DiscoveryRun
import foundry.domainlayer.discovery.domain.model.DiscoverySummary
import foundry.domainlayer.discovery.domain.model.PickOutcome
import java.time.LocalDate
import java.util.UUID

interface DiscoveryRunStore {
    fun exists(channelId: UUID, date: LocalDate): Boolean

    /** 채널의 그 날짜를 잡는다. 이미 있으면 쓰지 않고 false. 같은 트랜잭션에서 [id] 의 작업을 만들어야 한다. */
    fun insert(id: UUID, channelId: UUID, date: LocalDate): Boolean

    fun lock(runId: UUID): DiscoveryRun

    /** [waitingCount] 는 고를 때 기다리던 수다. 세지 않았으면 null. */
    fun finish(runId: UUID, outcome: PickOutcome, waitingCount: Int?)

    /** 이 작업이 이미 읽은 출처. 실패한 것은 뺀다. */
    fun findReadSources(jobId: UUID): Set<UUID>

    fun saveRead(channelId: UUID, jobId: UUID, sourceId: UUID, itemCount: Int)

    /** 이미 읽은 출처의 결과는 바꾸지 않는다. */
    fun saveFailure(channelId: UUID, jobId: UUID, sourceId: UUID, errorCode: String)

    /** 최근 것부터. */
    fun findRecent(channelId: UUID, limit: Int): List<DiscoverySummary>
}
