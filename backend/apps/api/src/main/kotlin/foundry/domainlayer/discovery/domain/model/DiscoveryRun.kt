package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.job.domain.model.JobStatus
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** 예약 실행이 소재를 고른 결과. */
enum class PickOutcome {
    PICKED,

    /** 사람의 확인을 기다리는 것이 많아 고르지 않았다. */
    WAITING_LIMIT,
    NO_CANDIDATE,

    /** 밀려 있던 사이 더 늦은 날짜의 실행이 생겼다. */
    SUPERSEDED,
}

/** 예약 실행. [id] 는 작업의 ID 와 같다. [outcome] 이 null 이면 아직 고르지 않았다. */
class DiscoveryRun(val id: UUID, val outcome: PickOutcome?, val superseded: Boolean)

/** 작업이 출처 하나를 읽은 결과. [errorCode] 가 null 이면 성공이고 [itemCount] 가 있다. */
class SourceResult(
    val sourceId: UUID,
    val sourceName: String,
    val errorCode: String?,
    val itemCount: Int?,
    val finishedAt: Instant,
)

/** 수집 작업 하나와 결과. [runDate] 와 그 아래는 예약 실행에만 있다. */
class DiscoverySummary(
    val jobId: UUID,
    val status: JobStatus,
    val createdAt: Instant,
    val runDate: LocalDate?,
    val pickOutcome: PickOutcome?,
    val waitingCount: Int?,
    val sources: List<SourceResult>,
)
