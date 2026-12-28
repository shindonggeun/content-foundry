package foundry.application.search

import java.time.Instant
import java.util.UUID

/** 검색과 읽기의 기록. 넣고 읽기만 한다. 대화와 채널은 답변 [UUID] 로 찾으므로, 없는 답변이면 예외를 던진다. */
interface SearchLog {
    fun addSearch(answerId: UUID, provider: SearchProvider, query: SearchQuery, outcome: SearchOutcome)

    /** 읽었으면 본문도 저장한다. 이 채널이 같은 주소에서 같은 본문을 읽은 적이 있으면 그 버전을 다시 가리킨다. */
    fun addRead(answerId: UUID, provider: PageProvider, url: WebUrl, outcome: PageOutcome)

    /** [answerId] 가 있는 대화의 검색 결과에 [url] 이 있었는가. */
    fun wasFound(answerId: UUID, url: WebUrl): Boolean

    /** 답변 하나의 기록을 오래된 것부터. [conversationId] 의 답변이 아니면 null. */
    fun findByAnswer(conversationId: UUID, answerId: UUID): WebActivity?
}

class WebActivity(val searches: List<SearchRecord>, val reads: List<ReadRecord>)

/** [reason] 이 null 이면 성공이다. */
class SearchRecord(
    val id: UUID,
    val provider: SearchProvider,
    val query: String,
    val reason: ToolFailure?,
    val httpStatus: Int?,
    val unresponsive: List<UnresponsiveEngine>,
    val results: List<FoundLink>,
    val createdAt: Instant,
)

/** 검색에 나왔을 뿐 읽은 것이 아니다. */
class FoundLink(val url: String, val title: String)

/** [version] 과 [finalUrl] 은 성공에만, [reason] 은 실패에만 있다. */
class ReadRecord(
    val id: UUID,
    val provider: PageProvider,
    val url: String,
    val reason: ToolFailure?,
    val httpStatus: Int?,
    val version: PageVersion?,
    val finalUrl: String?,
    val title: String?,
    val publishedAt: Instant?,
    val createdAt: Instant,
)

/** 저장한 본문의 설명. 본문은 밖으로 내보내지 않으므로 담지 않는다. [fetchedAt] 은 처음 저장한 시각이다. */
class PageVersion(
    val id: UUID,
    val versionNo: Int,
    val contentHash: String,
    val provider: PageProvider,
    val truncated: Boolean,
    val fetchedAt: Instant,
)
