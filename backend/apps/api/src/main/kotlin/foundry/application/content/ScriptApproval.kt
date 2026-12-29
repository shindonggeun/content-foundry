package foundry.application.content

import foundry.global.hash.stableHash
import java.time.Instant
import java.util.UUID

/** `contracts/openapi.yaml` 의 `ApprovalRequest.decision` 과 같다. */
enum class ApprovalDecision { APPROVE, REJECT }

/** 대본과 장면에 내린 결정 하나. 저장한 결정은 바뀌지 않고 새 결정만 쌓인다(ADR-058). */
class ScriptApproval(
    val id: UUID,
    val revisionId: UUID,
    val revisionNo: Int,
    /** 결정할 때의 [scriptSubjectHash]. */
    val subjectHash: String,
    val decision: ApprovalDecision,
    val notes: String?,
    val decidedAt: Instant,
    /** 결정한 revision 의 내용 해시. */
    val contentHash: String,
    /** 읽은 때 이 revision 이 콘텐츠의 현재 revision 이었다. */
    val onCurrentRevision: Boolean,
)

/** 검수한 사람이 보낸 결정. [revisionNo] 와 [subjectHash] 는 검수할 때 본 값이다. */
class NewScriptDecision(
    val decision: ApprovalDecision,
    val revisionNo: Int,
    val subjectHash: String,
    val notes: String? = null,
)

interface ScriptApprovalStore {
    /** [revision] 의 다음 결정을 넣는다. [ContentStore.lock] 으로 콘텐츠를 잠근 뒤에 부른다. */
    fun append(
        channelId: UUID,
        revision: RevisionSummary,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): ScriptApproval

    /**
     * revision 에 내린 결정을 마지막 것부터 [limit] 개까지. 이 채널의 revision 이 아니면 비어 있다.
     * 콘텐츠의 현재 revision 까지 한 문장으로 읽고 아무것도 잠그지 않는다.
     */
    fun findByRevision(channelId: UUID, revisionId: UUID, limit: Int): List<ScriptApproval>
}

/**
 * 대본 승인이 묶이는 해시 `approval-script-v1`. 규칙을 바꾸면 접두어를 올린다. 그러면 저장된 승인은 모두 무효가 된다.
 *
 * revision ID 를 넣어, 다른 revision 에 내린 승인은 내용이 같아도 쓰지 못한다.
 */
fun scriptSubjectHash(revisionId: UUID, contentHash: String): String =
    stableHash("approval-script-v1", "revisionId", "$revisionId", "contentHash", contentHash)
