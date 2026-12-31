package foundry.domainlayer.job.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.job.application.service.JobActions
import foundry.domainlayer.job.application.service.JobService
import foundry.domainlayer.job.application.service.JobWithActions
import foundry.domainlayer.job.application.service.Resolution
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobAttempt
import foundry.domainlayer.job.domain.model.JobPosition
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseLimit
import foundry.global.web.parseTimeCursor
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.timeCursor
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private val RESOLUTION = TextField("resolution", 1..16, Regex(Resolution.entries.joinToString("|")))
private val STATUS = TextField("status", 1..20, Regex("NEEDS_RECONCILIATION|READY|FAILED"))
private val DISPATCH_GENERATION = IntegerField("dispatchGeneration", 1L..Int.MAX_VALUE)

class JobAcceptedResponse(val jobId: UUID, val status: JobStatus, val statusUrl: String)

class JobResponse(
    val jobId: UUID,
    val channelId: UUID,
    val subjectType: String,
    val topicId: UUID?,
    val contentId: UUID?,
    val revisionId: UUID?,
    val type: String,
    val status: JobStatus,
    val actions: JobActions,
    val attempts: List<JobAttemptResponse>,
    val dispatchGeneration: Int,
    val lastErrorCode: String?,
    val nextRunAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

class JobAttemptResponse(
    val attemptNo: Int, val startedAt: Instant, val endedAt: Instant?, val outcome: String?, val errorCode: String?,
    val problems: List<JobProblemResponse>,
)

class JobProblemResponse(val code: String, val sceneNo: Int?)

class JobPageResponse(val items: List<JobResponse>, val nextCursor: String?)

@RestController
@Profile("api")
class JobController(private val jobs: JobService, private val json: JsonMapper) {
    /** 요청 본문은 없다. 보내도 읽지 않는다. */
    @PostMapping("/api/v1/channels/{channelId}/discovery-runs")
    fun startDiscoveryRun(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val channel = parseUuid("channelId", channelId)
        val hash = requestHash("POST", "/api/v1/channels/$channel/discovery-runs")
        return jobs.startDiscoveryRun(
            session.actor,
            channel,
            IdempotentRequest("startDiscoveryRun", request.idempotencyKey(), hash),
            request.traceId,
        ) { accepted(it) }.toResponseEntity()
    }

    @GetMapping("/api/v1/channels/{channelId}/jobs")
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) contentId: String?,
        @RequestParam(required = false) topicId: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): JobPageResponse {
        val page = jobs.list(
            session.actor,
            parseUuid("channelId", channelId),
            status?.let(::parseStatus),
            contentId?.let { parseUuid("contentId", it) },
            topicId?.let { parseUuid("topicId", it) },
            cursor?.let { parseTimeCursor(it, ::JobPosition) },
            parseLimit(limit),
        )
        return JobPageResponse(page.items.map { it.toResponse() }, page.next?.let { timeCursor(it.createdAt, it.id) })
    }

    @GetMapping("/api/v1/jobs/{jobId}")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable jobId: String): JobResponse =
        jobs.getWithActions(session.actor, parseUuid("jobId", jobId)).toResponse()

    /** 요청 본문은 없다. 보내도 읽지 않는다. */
    @PostMapping("/api/v1/jobs/{jobId}/retry")
    fun retry(
        @AuthenticationPrincipal session: Session,
        @PathVariable jobId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val job = parseUuid("jobId", jobId)
        val retry = IdempotentRequest("retryJob", request.idempotencyKey(), requestHash("POST", "/api/v1/jobs/$job/retry"))
        return jobs.retry(session.actor, job, retry, request.traceId) { accepted(it) }.toResponseEntity()
    }

    /** 요청 본문은 없다. 보내도 읽지 않는다. */
    @PostMapping("/api/v1/jobs/{jobId}/cancel")
    fun cancel(
        @AuthenticationPrincipal session: Session,
        @PathVariable jobId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val job = parseUuid("jobId", jobId)
        val cancel = IdempotentRequest("cancelJob", request.idempotencyKey(), requestHash("POST", "/api/v1/jobs/$job/cancel"))
        return jobs.cancel(session.actor, job, cancel, request.traceId) { accepted(it) }.toResponseEntity()
    }

    @PostMapping("/api/v1/jobs/{jobId}/reconcile", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun reconcile(
        @AuthenticationPrincipal session: Session,
        @PathVariable jobId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val job = parseUuid("jobId", jobId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(RESOLUTION, STATUS, DISPATCH_GENERATION)
        return jobs.reconcile(
            session.actor,
            job,
            Resolution.valueOf(body.getValue("resolution")),
            JobStatus.valueOf(body.getValue("status")),
            body.getValue("dispatchGeneration").toInt(),
            IdempotentRequest("reconcileJob", key, requestHash("POST", "/api/v1/jobs/$job/reconcile", body)),
            request.traceId,
        ) { accepted(it) }.toResponseEntity()
    }

    private fun parseStatus(value: String): JobStatus =
        JobStatus.entries.find { it.name == value } ?: invalid("status", "모르는 상태입니다")

    private fun accepted(job: Job): StoredResponse {
        val url = "/api/v1/jobs/${job.id}"
        val body = json.writeValueAsString(JobAcceptedResponse(job.id, job.status, url))
        return StoredResponse(HttpStatus.ACCEPTED.value(), body, location = url)
    }

    private fun JobWithActions.toResponse() = job.toResponse(actions)

    private fun Job.toResponse(actions: JobActions) = JobResponse(
        jobId = id,
        channelId = channelId,
        subjectType = when {
            revision != null -> "REVISION"
            topic != null -> "TOPIC"
            else -> "CHANNEL"
        },
        topicId = topic?.id,
        contentId = revision?.contentId,
        revisionId = revision?.id,
        type = type.name,
        status = status,
        actions = actions,
        attempts = attempts.map { it.toResponse() },
        dispatchGeneration = dispatchGeneration,
        lastErrorCode = lastErrorCode,
        // 다른 상태의 next_run_at 은 지난 예정 시각이라 보내지 않는다
        nextRunAt = nextRunAt.takeIf { status == JobStatus.RETRY_WAIT },
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun JobAttempt.toResponse() = JobAttemptResponse(
        attemptNo, startedAt, endedAt, outcome, errorCode, problems.map { JobProblemResponse(it.code, it.sceneNo) },
    )
}
