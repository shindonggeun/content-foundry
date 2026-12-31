package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.application.service.RequestedScriptReview
import foundry.domainlayer.content.application.service.ScriptReviewRequests
import foundry.domainlayer.content.domain.model.ContentState
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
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

class RequestedScriptReviewResponse(val contentId: UUID, val revisionId: UUID, val state: ContentState, val version: Int)

@RestController
@Profile("api")
class ScriptReviewRequestController(private val reviews: ScriptReviewRequests, private val json: JsonMapper) {
    @PostMapping("/api/v1/revisions/{revisionId}/script-review-requests", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun request(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val revision = parseUuid("revisionId", revisionId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(SUBJECT_VERSION, SUBJECT_HASH)
        val hash = requestHash("POST", "/api/v1/revisions/$revision/script-review-requests", body)
        return reviews.request(
            session.actor,
            revision,
            revisionNo = body.getValue(SUBJECT_VERSION.name).toInt(),
            subjectHash = body.getValue(SUBJECT_HASH.name),
            IdempotentRequest("requestScriptReview", key, hash),
            request.traceId,
        ) { StoredResponse(HttpStatus.OK.value(), json.writeValueAsString(it.toResponse())) }.toResponseEntity()
    }

    private fun RequestedScriptReview.toResponse() = RequestedScriptReviewResponse(contentId, revisionId, state, version)
}
