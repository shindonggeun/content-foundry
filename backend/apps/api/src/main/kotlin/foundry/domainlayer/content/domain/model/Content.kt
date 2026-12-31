package foundry.domainlayer.content.domain.model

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
    val archivedAt: Instant? = null,
)

/** [claims] 가 [scriptSubjectHash] 를 정하므로 기본값을 두지 않는다. 읽지 않고 만들면 연결을 빠뜨린 승인이 유효해진다. */
class RevisionSummary(
    val id: UUID,
    val revisionNo: Int,
    val title: String,
    val sceneCount: Int,
    val contentHash: String,
    val createdAt: Instant,
    /** 읽은 때의 연결 묶음. 붙인 적이 없으면 null. */
    val claims: ClaimSetDigest?,
)

/**
 * [source] 는 대화의 답변으로 만든 revision 에만 있다. 직접 편집했으면 null.
 * [replacedSeq] 는 그중 장면 하나만 바꿔 만든 revision 에만 있는 그 장면의 자리다.
 */
class Revision(
    val channelId: UUID,
    val contentId: UUID,
    val summary: RevisionSummary,
    val scenes: List<Scene>,
    val source: RevisionSource?,
    val replacedSeq: Int?,
)

/** revision 을 만든 대화의 답변. 저장할 때 옮겨 적은 값이다. content 는 conversation 을 참조하지 않아 글자로 받는다. */
data class RevisionSource(
    val conversationId: UUID,
    val messageId: UUID,
    val templateId: UUID? = null,
    val templateVersion: Int? = null,
    val provider: String? = null,
    val model: String? = null,
    val importedFrom: String? = null,
)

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
