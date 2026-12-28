package foundry.api.search

import foundry.api.parseUuid
import foundry.application.ResourceNotFoundException
import foundry.application.auth.Session
import foundry.application.conversation.ConversationService
import foundry.application.search.PageProvider
import foundry.application.search.PageVersion
import foundry.application.search.ReadRecord
import foundry.application.search.SearchLog
import foundry.application.search.SearchProvider
import foundry.application.search.SearchRecord
import foundry.application.search.ToolFailure
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

class WebActivityResponse(val searches: List<WebSearchResponse>, val reads: List<WebPageReadResponse>)

class WebSearchResponse(
    val searchId: UUID,
    val provider: SearchProvider,
    val query: String,
    val reason: ToolFailure?,
    val httpStatus: Int?,
    val unresponsive: List<UnresponsiveEngineResponse>,
    val results: List<FoundLinkResponse>,
    val createdAt: Instant,
)

class UnresponsiveEngineResponse(val engine: String, val message: String)

class FoundLinkResponse(val url: String, val title: String)

class WebPageReadResponse(
    val readId: UUID,
    val provider: PageProvider,
    val url: String,
    val reason: ToolFailure?,
    val httpStatus: Int?,
    val version: WebPageVersionResponse?,
    val finalUrl: String?,
    val title: String?,
    val publishedAt: Instant?,
    val createdAt: Instant,
)

class WebPageVersionResponse(
    val versionId: UUID,
    val versionNo: Int,
    val contentHash: String,
    val provider: PageProvider,
    val truncated: Boolean,
    val fetchedAt: Instant,
)

/** 답변이 검색하고 읽은 기록. 저장한 본문은 내보내지 않는다. */
@RestController
@Profile("api")
class WebActivityController(private val conversations: ConversationService, private val log: SearchLog) {
    /** 대화를 읽을 수 있으면 이 기록도 읽는다. */
    @GetMapping("/api/v1/conversations/{conversationId}/messages/{messageId}/web-activity")
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        @PathVariable messageId: String,
    ): WebActivityResponse {
        val conversation = parseUuid("conversationId", conversationId)
        val message = parseUuid("messageId", messageId)
        conversations.get(session.actor, conversation, before = null, limit = 1)
        val activity = log.findByAnswer(conversation, message) ?: throw ResourceNotFoundException()
        return WebActivityResponse(activity.searches.map { it.toResponse() }, activity.reads.map { it.toResponse() })
    }

    private fun SearchRecord.toResponse() = WebSearchResponse(
        searchId = id,
        provider = provider,
        query = query,
        reason = reason,
        httpStatus = httpStatus,
        unresponsive = unresponsive.map { UnresponsiveEngineResponse(it.engine, it.message) },
        results = results.map { FoundLinkResponse(it.url, it.title) },
        createdAt = createdAt,
    )

    private fun ReadRecord.toResponse() = WebPageReadResponse(
        readId = id,
        provider = provider,
        url = url,
        reason = reason,
        httpStatus = httpStatus,
        version = version?.toResponse(),
        finalUrl = finalUrl,
        title = title,
        publishedAt = publishedAt,
        createdAt = createdAt,
    )

    private fun PageVersion.toResponse() = WebPageVersionResponse(
        versionId = id,
        versionNo = versionNo,
        contentHash = contentHash,
        provider = provider,
        truncated = truncated,
        fetchedAt = fetchedAt,
    )
}
