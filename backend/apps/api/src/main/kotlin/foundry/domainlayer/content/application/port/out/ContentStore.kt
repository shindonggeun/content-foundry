package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentPosition
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.Revision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSource
import java.util.UUID

interface ContentStore {
    /** 콘텐츠를 만들 수 없는 상태의 주제면 null. 주제의 채널을 그대로 쓴다. */
    fun insert(id: UUID, topicId: UUID, state: ContentState): Content?

    /** 콘텐츠가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(contentId: UUID, userId: UUID): Content?

    /** [revisionId] 가 속한 콘텐츠. 지난 revision 이어도 찾는다. 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByRevisionAndMember(revisionId: UUID, userId: UUID): Content?

    /** 장면까지 읽는다. revision 이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findRevisionByMember(contentId: UUID, revisionNo: Int, userId: UUID): Revision?

    /** [revisionId] 의 장면 수. 지난 revision 이어도 찾고, 이 채널에 없으면 null. 권한은 부르는 쪽이 확인한다. */
    fun findSceneCount(channelId: UUID, revisionId: UUID): Int?

    /** 채널의 콘텐츠를 [after] 다음부터 [limit] 개까지. [after] 가 null 이면 처음부터, [state] 가 null 이면 모든 상태다. */
    fun findByChannel(
        channelId: UUID,
        state: ContentState?,
        after: ContentPosition?,
        limit: Int,
        archived: Boolean = false,
        q: String? = null,
    ): List<Content>

    /** 트랜잭션이 끝날 때까지 콘텐츠를 잠그고 읽는다. 이 채널의 콘텐츠가 아니면 null. */
    fun lock(channelId: UUID, contentId: UUID): Content?

    /** 콘텐츠를 잠근 트랜잭션에서 보관 여부를 확인하고 채널의 보관 변경과 직렬화한다. */
    fun requireActiveTarget(channelId: UUID, contentId: UUID)

    /**
     * [content] 의 다음 revision 과 장면, 출처를 넣고 현재 revision 으로 삼는다. [lock] 으로 읽은 [content] 만 받는다.
     * [replacedSeq] 는 [source] 의 답변으로 바꾼 장면 하나의 자리이고, 전체를 저장하면 null 이다.
     */
    fun appendRevision(
        content: Content,
        draft: RevisionDraft,
        contentHash: String,
        state: ContentState,
        source: RevisionSource?,
        replacedSeq: Int?,
    ): Content

    /**
     * 내용은 두고 상태만 바꾼다. 편집 중인 사람이 알 수 있게 `version` 은 오른다. [lock] 으로 읽은 [content] 만 받는다.
     * 갈 수 있는 상태인지는 부르는 쪽이 [ContentState] 로 정한다.
     */
    fun changeState(content: Content, state: ContentState)
}
