package foundry.domainlayer.search.domain.model

import java.time.Instant
import java.util.UUID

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
