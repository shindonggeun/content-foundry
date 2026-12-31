package foundry.domainlayer.speech.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.speech.application.service.AcceptedNarration
import foundry.domainlayer.speech.application.service.NarrationJobs
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.expectedVersion
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseUuid
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

class NarrationJobResponse(val jobId: UUID, val status: JobStatus, val statusUrl: String, val created: Boolean)

class NarrationJobsAcceptedResponse(
    val trackId: UUID, val lineCount: Int, val readyCount: Int, val jobs: List<NarrationJobResponse>,
)

@RestController
@Profile("api")
internal class NarrationJobController(private val narration: NarrationJobs, private val json: JsonMapper) {
    @PostMapping("/api/v1/revisions/{revisionId}/narration-jobs")
    fun start(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val id = parseUuid("revisionId", revisionId)
        val version = request.expectedVersion()
        val key = request.idempotencyKey()
        if (request.inputStream.read() != -1) invalid("", "본문 없이 요청하세요")
        val hash = requestHash("POST", "/api/v1/revisions/$id/narration-jobs", mapOf("If-Match" to version.toString()))
        return narration.start(
            session.actor, id, version, IdempotentRequest("startNarrationJobs", key, hash), request.traceId,
        ) { StoredResponse(HttpStatus.ACCEPTED.value(), json.writeValueAsString(it.toResponse())) }.toResponseEntity()
    }

    private fun AcceptedNarration.toResponse() = NarrationJobsAcceptedResponse(
        trackId, lineCount, readyCount, jobs.map { NarrationJobResponse(it.id, it.status, "/api/v1/jobs/${it.id}", it.created) },
    )
}
