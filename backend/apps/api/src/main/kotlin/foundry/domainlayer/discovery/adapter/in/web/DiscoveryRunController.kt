package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.discovery.application.service.DiscoveryRunService
import foundry.domainlayer.discovery.domain.model.DiscoverySummary
import foundry.domainlayer.discovery.domain.model.PickOutcome
import foundry.domainlayer.discovery.domain.model.SourceResult
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.global.web.parseUuid
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class DiscoveryRunListResponse(val items: List<DiscoveryRunResponse>)

class DiscoveryRunResponse(
    val jobId: UUID,
    val status: JobStatus,
    val createdAt: Instant,
    /** null 이면 사람이 접수한 실행이고 아래 둘도 null 이다. */
    val runDate: LocalDate?,
    val pickOutcome: PickOutcome?,
    val waitingCount: Int?,
    val sources: List<DiscoverySourceResponse>,
)

class DiscoverySourceResponse(
    val sourceId: UUID,
    val name: String,
    /** null 이면 성공이다. */
    val errorCode: String?,
    val itemCount: Int?,
    val finishedAt: Instant,
)

/** 접수는 `JobController` 가 맡는다. */
@RestController
@Profile("api")
class DiscoveryRunController(private val runs: DiscoveryRunService) {
    @GetMapping("/api/v1/channels/{channelId}/discovery-runs")
    fun list(@AuthenticationPrincipal session: Session, @PathVariable channelId: String): DiscoveryRunListResponse =
        DiscoveryRunListResponse(runs.listRecent(session.actor, parseUuid("channelId", channelId)).map { it.toResponse() })

    private fun DiscoverySummary.toResponse() = DiscoveryRunResponse(
        jobId, status, createdAt, runDate, pickOutcome, waitingCount, sources.map { it.toResponse() },
    )

    private fun SourceResult.toResponse() =
        DiscoverySourceResponse(sourceId, sourceName, errorCode, itemCount, finishedAt)
}
