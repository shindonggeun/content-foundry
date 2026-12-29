package foundry.api.content

import foundry.api.EventStream
import foundry.api.parseUuid
import foundry.application.auth.Session
import foundry.application.content.ContentState
import foundry.application.job.ContentProgress
import foundry.application.job.JobStatus
import foundry.application.job.ProgressClient
import foundry.application.job.ProgressStreamer
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.time.Duration

class SnapshotEvent(
    val contentId: UUID,
    val version: Int,
    val state: ContentState,
    val revisionNo: Int?,
    val jobs: Map<JobStatus, Int>,
)

@RestController
@Profile("api")
class ContentEventController(private val progress: ProgressStreamer, private val json: JsonMapper) {
    /**
     * 요청 스레드에서 끝까지 쓰고, `produces` 를 적지 않는다. 이유는 답변 스트림과 같다(ADR-033).
     * 브라우저가 스스로 붙이는 헤더라 [lastEventId] 는 형식이 틀려도 거절하지 않는다.
     */
    @GetMapping("/api/v1/contents/{contentId}/events")
    fun stream(
        @AuthenticationPrincipal session: Session,
        @PathVariable contentId: String,
        @RequestHeader("Last-Event-ID", required = false) lastEventId: String?,
        response: HttpServletResponse,
    ) = progress.stream(session, parseUuid("contentId", contentId), lastEventId, ProgressEvents(response, json))
}

/** 진행을 [EventStream] 으로 쓴다. */
internal class ProgressEvents(response: HttpServletResponse, json: JsonMapper) : ProgressClient {
    private val stream = EventStream(response, json)

    override fun open(retry: Duration) {
        stream.open()
        stream.retry(retry)
    }

    override fun snapshot(progress: ContentProgress) = stream.send(
        "snapshot", progress.run { SnapshotEvent(contentId, version, state, revisionNo, jobCounts) }, progress.id,
    )

    override fun heartbeat() = stream.heartbeat()
}
