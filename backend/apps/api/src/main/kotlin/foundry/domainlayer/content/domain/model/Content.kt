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
