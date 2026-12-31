package foundry.domainlayer.search.application.port.out

import foundry.domainlayer.search.domain.model.WebUrl
import java.time.Instant
import java.util.UUID

/**
 * 대화에서 `read_page` 로 읽어 저장한 원문. 사람이 근거를 저장하고 검토할 때 쓴다.
 * 모델의 도구가 쓰는 [SearchLog] 와 나눠, 저장한 본문을 모델에 주는 길이 생기지 않게 한다.
 */
interface ReadPages {
    /**
     * [conversationId] 의 `seq` 가 [upToSeq] 이하인 답변이 [urls] 를 가장 최근에 성공해 읽은 원문 버전.
     * 읽지 못했거나 검색 결과에만 나온 주소는 빠진다. 가장 최근 버전이 가짜 공급사의 것이면 그 앞의 버전을 찾지 않고 뺀다.
     */
    fun findLatest(conversationId: UUID, upToSeq: Int, urls: Set<WebUrl>): Map<WebUrl, UUID>

    /**
     * 어느 대화에서든 이 채널이 [urls] 를 가장 최근에 성공해 읽은 원문 버전. 가짜 공급사의 버전도 그대로 답한다.
     * 본문이 앞의 버전으로 돌아올 수 있어 가장 큰 번호가 최근에 읽은 버전은 아니다.
     */
    fun findCurrent(channelId: UUID, urls: Set<WebUrl>): Map<WebUrl, UUID>

    /**
     * 이 채널이 [urls] 에서 [since] 부터 본 원문 버전 모두. [since] 까지 가장 최근에 읽은 것과 그 뒤에 읽은 것이다. 둘 이상이면
     * 그사이 본문이 바뀌었다. 읽은 기록이 없는 주소는 빠진다. [since] 는 DB 의 시각이다.
     */
    fun findSeenSince(channelId: UUID, urls: Set<WebUrl>, since: Instant): Map<WebUrl, Set<UUID>>

    /** [findLatest] 로 찾은 버전의 저장된 본문. */
    fun body(channelId: UUID, versionId: UUID): String
}
