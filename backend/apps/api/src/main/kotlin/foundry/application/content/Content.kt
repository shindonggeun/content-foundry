package foundry.application.content

import java.time.Instant
import java.util.UUID

/** [version] 은 행을 바꿀 때마다 오르는 편집 충돌 검사용 값이고, 내용의 순번인 [RevisionSummary.revisionNo] 와 다르다. */
class Content(
    val id: UUID,
    val channelId: UUID,
    val topicId: UUID,
    val topicTitle: String,
    val state: ContentState,
    val version: Int,
    val currentRevision: RevisionSummary?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

class RevisionSummary(
    val id: UUID,
    val revisionNo: Int,
    val title: String,
    val sceneCount: Int,
    val contentHash: String,
    val createdAt: Instant,
)

class Revision(val contentId: UUID, val summary: RevisionSummary, val scenes: List<Scene>)

class Scene(val id: UUID, val seq: Int, val content: SceneDraft)

/** 저장할 revision 의 내용. [scenes] 의 순서가 `seq` 다. */
data class RevisionDraft(val title: String, val scenes: List<SceneDraft>)

/** [durationMs] 는 목표 길이다. 실제 길이는 음성을 만든 뒤 정해진다. */
data class SceneDraft(
    val durationMs: Int,
    val narration: String,
    val caption: String,
    val imagePrompt: String? = null,
    val videoPrompt: String? = null,
)

/** 쪽을 나눈 자리. 만든 시각 순서이고 같은 시각은 ID 로 가른다. 방향은 조회마다 다르다. */
class ContentPosition(val createdAt: Instant, val id: UUID)

interface ContentStore {
    /** 콘텐츠를 만들 수 없는 상태의 주제면 null. 주제의 채널을 그대로 쓴다. */
    fun insert(id: UUID, topicId: UUID, state: ContentState): Content?

    /** 콘텐츠가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(contentId: UUID, userId: UUID): Content?

    /** [revisionId] 가 속한 콘텐츠. 지난 revision 이어도 찾는다. 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByRevisionAndMember(revisionId: UUID, userId: UUID): Content?

    /** 장면까지 읽는다. revision 이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findRevisionByMember(contentId: UUID, revisionNo: Int, userId: UUID): Revision?

    /** 채널의 콘텐츠를 [after] 다음부터 [limit] 개까지. [after] 가 null 이면 처음부터, [state] 가 null 이면 모든 상태다. */
    fun findByChannel(channelId: UUID, state: ContentState?, after: ContentPosition?, limit: Int): List<Content>

    /** 트랜잭션이 끝날 때까지 콘텐츠를 잠그고 읽는다. 이 채널의 콘텐츠가 아니면 null. */
    fun lock(channelId: UUID, contentId: UUID): Content?

    /** [content] 의 다음 revision 과 장면을 넣고 현재 revision 으로 삼는다. [lock] 으로 읽은 [content] 만 받는다. */
    fun appendRevision(content: Content, draft: RevisionDraft, contentHash: String, state: ContentState): Content

    /**
     * 내용은 두고 상태만 바꾼다. 편집 중인 사람이 알 수 있게 `version` 은 오른다. [lock] 으로 읽은 [content] 만 받는다.
     * 갈 수 있는 상태인지는 부르는 쪽이 [ContentState] 로 정한다.
     */
    fun changeState(content: Content, state: ContentState)
}
