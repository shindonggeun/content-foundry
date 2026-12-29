package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.application.port.out.ContentHistoryEvent
import foundry.domainlayer.content.application.service.ContentHistoryService
import foundry.global.web.parseLimit
import foundry.global.web.parseUuid
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

class ContentHistoryEventResponse(
    val eventId: UUID,
    val occurredAt: Instant,
    val type: String,
    val traceId: String,
    val revisionNo: Int?,
)

class ContentHistoryPageResponse(val items: List<ContentHistoryEventResponse>, val nextCursor: String?)

/** 콘텐츠의 제작 과정. 렌더 타임라인이나 SSE 진행 조회와 다르다. */
@RestController
@Profile("api")
class ContentHistoryController(private val history: ContentHistoryService) {
    @GetMapping("/api/v1/contents/{contentId}/history")
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable contentId: String,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): ContentHistoryPageResponse {
        val page = history.list(
            session.actor,
            parseUuid("contentId", contentId),
            cursor?.let(::parseCursor),
            parseLimit(limit),
        )
        return ContentHistoryPageResponse(page.items.map { it.toResponse() }, page.next?.toCursor())
    }

    private fun ContentHistoryEvent.toResponse() =
        ContentHistoryEventResponse(id, occurredAt, type, traceId, revisionNo)
}
