package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.discovery.application.service.ResearchJobs
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.IntegerField
import foundry.global.web.idempotencyKey
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** 조사한 적이 없는 주제는 0 이다. */
private val SUBJECT_VERSION = IntegerField("subjectVersion", 0L..Int.MAX_VALUE)

/** `contracts/openapi.yaml` 의 `JobAccepted`. */
class ResearchJobAcceptedResponse(val jobId: UUID, val status: JobStatus, val statusUrl: String)

@RestController
@Profile("api")
class ResearchJobController(private val research: ResearchJobs, private val json: JsonMapper) {
    @PostMapping("/api/v1/topics/{topicId}/research-jobs", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun start(
        @AuthenticationPrincipal session: Session,
        @PathVariable topicId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val topic = parseUuid("topicId", topicId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(SUBJECT_VERSION)
        val hash = requestHash("POST", "/api/v1/topics/$topic/research-jobs", body)
        return research.start(
            session.actor, topic, body.getValue("subjectVersion").toInt(),
            IdempotentRequest("startResearchJob", key, hash), request.traceId,
        ) { it.toStored() }.toResponseEntity()
    }

    private fun Job.toStored(): StoredResponse {
        val url = "/api/v1/jobs/$id"
        return StoredResponse(
            HttpStatus.ACCEPTED.value(), json.writeValueAsString(ResearchJobAcceptedResponse(id, status, url)), location = url,
        )
    }
}
