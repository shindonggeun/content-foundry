package foundry.domainlayer.search.application.port.out

import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.WebUrl

sealed interface SearchSource {
    val provider: SearchProvider
}

/** 공급사가 직접 실행하므로 앱이 호출할 검색 함수가 없다. */
object HostedSearch : SearchSource {
    override val provider = SearchProvider.CHATGPT
}

/**
 * 검색 서버. 실패도 [SearchOutcome] 으로 돌려준다. 예외는 DB 트랜잭션 안에서 부를 때만 던진다.
 * 부르는 스레드가 interrupt 되면 그 표시를 남긴 채 바로 실패로 돌아온다.
 */
interface SearchPort : SearchSource {
    fun search(query: SearchQuery): SearchOutcome
}

/** 원문 읽기. 실패, 예외, interrupt 의 규칙은 [SearchPort] 와 같다. 내부망에 접속하지 않는 것은 구현이 지킨다. */
interface PagePort {
    val provider: PageProvider

    fun read(url: WebUrl): PageOutcome
}
