package foundry.domainlayer.search.adapter.out.fake

import foundry.domainlayer.search.application.port.out.PagePort
import foundry.domainlayer.search.application.port.out.SearchPort
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.SearchResult
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.transaction.requireNoTransaction

/**
 * 외부에 접속하지 않는 검색. 같은 검색어에는 항상 같은 결과를 낸다.
 * 화면이 실패와 빈 결과를 볼 수 있게 검색어에 "실패"나 "없음"이 있으면 그렇게 답한다.
 */
class FakeSearch : SearchPort {
    override val provider = SearchProvider.FAKE

    override fun search(query: SearchQuery): SearchOutcome {
        requireNoTransaction()
        return when {
            "실패" in query.value -> SearchOutcome.Failed(ToolFailure.SEARCH_UNAVAILABLE)
            "없음" in query.value -> SearchOutcome.Found(emptyList())
            else -> SearchOutcome.Found(
                (1..3).map {
                    val url = checkNotNull(WebUrl.parse("https://fake.example.test/$it"))
                    SearchResult(url, "가짜 검색 결과 $it", "가짜 요약입니다. 검색 서버를 부르지 않았습니다.", "fake")
                },
            )
        }
    }
}

/** 외부에 접속하지 않는 읽기. 어떤 주소든 같은 글이다. */
class FakePages : PagePort {
    override val provider = PageProvider.FAKE

    override fun read(url: WebUrl): PageOutcome {
        requireNoTransaction()
        return PageOutcome.Read(
            WebPage(
                finalUrl = url,
                mediaType = "text/plain",
                title = "가짜 문서",
                publishedAt = null,
                text = "가짜 원문입니다. 외부에 접속하지 않았습니다.",
                truncated = false,
            ),
        )
    }
}
