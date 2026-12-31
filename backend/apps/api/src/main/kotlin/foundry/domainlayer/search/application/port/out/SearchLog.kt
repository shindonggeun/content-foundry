package foundry.domainlayer.search.application.port.out

import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.WebActivity
import foundry.domainlayer.search.domain.model.WebUrl
import java.util.UUID

/** 검색과 읽기의 기록. 넣고 읽기만 한다. 대화와 채널은 답변 [UUID] 로 찾으므로, 없는 답변이면 예외를 던진다. */
interface SearchLog {
    fun addSearch(answerId: UUID, provider: SearchProvider, query: SearchQuery, outcome: SearchOutcome)

    /** 읽었으면 본문도 저장한다. 이 채널이 같은 주소에서 같은 본문을 읽은 적이 있으면 그 버전을 다시 가리킨다. */
    fun addRead(answerId: UUID, provider: PageProvider, url: WebUrl, outcome: PageOutcome)

    /** [answerId] 의 검색 결과에 [url] 이 있었는가. [wholeConversation] 이면 같은 대화의 다른 답변이 찾은 것도 본다. */
    fun wasFound(answerId: UUID, url: WebUrl, wholeConversation: Boolean): Boolean

    /** 답변 하나의 기록을 오래된 것부터. [conversationId] 의 답변이 아니면 null. */
    fun findByAnswer(conversationId: UUID, answerId: UUID): WebActivity?
}
