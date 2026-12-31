package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.content.domain.model.ClaimLinks
import foundry.domainlayer.content.domain.model.ClaimSet
import foundry.domainlayer.content.domain.model.ClaimSetOrigin
import foundry.domainlayer.content.domain.model.Content
import java.util.UUID

interface RevisionClaimStore {
    /**
     * [content] 의 현재 revision 에 [links] 를 다음 번호의 묶음으로 붙인다.
     *
     * [ContentStore.lock] 으로 잠근 트랜잭션에서만 부른다. 잠그지 않아도 DB 가 지난 revision 과 겹친 번호를 거절하지만,
     * 진 쪽이 409 가 아니라 제약 위반이나 교착으로 끝난다.
     *
     * [links] 의 주제는 [content] 의 주제이고, 항목은 정렬하기 전에 `problems` 를 통과한 것이다. 봉인한 회차인지, 주장이 그
     * 회차에 있는지는 discovery 의 유스케이스가 먼저 확인한다. 여기서는 제약 위반으로만 드러나 이유를 알릴 수 없다.
     */
    fun append(content: Content, links: ClaimLinks, origin: ClaimSetOrigin, actorId: UUID, traceId: String): ClaimSet

    /** 그 revision 의 지금 연결. 붙인 적이 없거나 이 채널의 revision 이 아니면 null. 권한은 부르는 쪽이 확인한다. */
    fun findLatest(channelId: UUID, revisionId: UUID): ClaimSet?
}
