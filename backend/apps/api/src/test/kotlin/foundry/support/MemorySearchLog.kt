package foundry.support

import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.FoundLink
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.PageVersion
import foundry.domainlayer.search.domain.model.ReadRecord
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.SearchRecord
import foundry.domainlayer.search.domain.model.WebActivity
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.hash.sha256Hex
import java.time.Instant
import java.util.UUID

/** 메모리에 둔 기록. 모든 답변이 한 대화에 있다고 본다. SQL 과 제약은 PostgreSQL 테스트가 본다. */
class MemorySearchLog : SearchLog {
    private val searches = mutableListOf<Pair<UUID, SearchRecord>>()
    private val reads = mutableListOf<Pair<UUID, ReadRecord>>()

    /** 저장하기 전에 부른다. 던지면 DB 장애다. */
    var beforeSave: () -> Unit = {}

    @Synchronized
    override fun addSearch(answerId: UUID, provider: SearchProvider, query: SearchQuery, outcome: SearchOutcome) {
        beforeSave()
        val failure = outcome as? SearchOutcome.Failed
        val links = (outcome as? SearchOutcome.Found)?.results.orEmpty().map { FoundLink(it.url.value, it.title) }
        searches += answerId to SearchRecord(
            UUID.randomUUID(), provider, query.value, failure?.reason, failure?.httpStatus, outcome.unresponsive, links, Instant.EPOCH,
        )
    }

    @Synchronized
    override fun addRead(answerId: UUID, provider: PageProvider, url: WebUrl, outcome: PageOutcome) {
        beforeSave()
        val failure = outcome as? PageOutcome.Failed
        val page = (outcome as? PageOutcome.Read)?.page
        val version = page?.let {
            val known = reads.mapNotNull { (_, read) -> read.version.takeIf { read.url == url.value } }
            val hash = sha256Hex(page.text.toByteArray())
            known.find { it.contentHash == hash } ?: PageVersion(
                UUID.randomUUID(), (known.maxOfOrNull { it.versionNo } ?: 0) + 1, hash, provider, page.truncated, Instant.EPOCH,
            )
        }
        reads += answerId to ReadRecord(
            UUID.randomUUID(), provider, url.value, failure?.reason, failure?.httpStatus, version, page?.finalUrl?.value,
            page?.title, page?.publishedAt, Instant.EPOCH,
        )
    }

    @Synchronized
    override fun wasFound(answerId: UUID, url: WebUrl, wholeConversation: Boolean) = searches.any { (answer, search) ->
        (wholeConversation || answer == answerId) && search.results.any { it.url == url.value }
    }

    @Synchronized
    override fun findByAnswer(conversationId: UUID, answerId: UUID) = WebActivity(
        searches.filter { it.first == answerId }.map { it.second },
        reads.filter { it.first == answerId }.map { it.second },
    )
}
