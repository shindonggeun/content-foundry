package foundry.domainlayer.content.domain.model

import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.global.hash.stableHash
import java.time.Instant
import java.util.UUID

/** `contracts/openapi.yaml` 의 `ApprovalRequest.decision` 과 같다. */
enum class ApprovalDecision { APPROVE, REJECT }

/** 시간대는 설정 버전과 별도로 바뀔 수 있으므로 승인 당시 값으로 고정한다. */
data class ApprovedProductionSettings(
    val version: Int,
    val values: ProductionSettingsValues,
    val zoneId: String,
    val usingDefaults: Boolean,
)

/** 대본과 장면에 내린 결정 하나. 저장한 결정은 바뀌지 않고 새 결정만 쌓인다(ADR-058). */
class ScriptApproval(
    val id: UUID,
    /** 결정한 revision 을 읽은 때의 값. 내용은 그대로지만 연결은 결정한 뒤에도 바뀐다. */
    val revision: RevisionSummary,
    /** 결정할 때의 [scriptSubjectHash]. */
    val subjectHash: String,
    val decision: ApprovalDecision,
    val notes: String?,
    val decidedAt: Instant,
    /** 읽은 때 이 revision 이 콘텐츠의 현재 revision 이었다. */
    val onCurrentRevision: Boolean,
    /** 반려 또는 스냅샷 도입 전 결정이면 null. 현재 설정으로 보충하지 않는다. */
    val productionSettings: ApprovedProductionSettings?,
)

/** 검수한 사람이 보낸 결정. [revisionNo] 와 [subjectHash] 는 검수할 때 본 값이다. */
class NewScriptDecision(
    val decision: ApprovalDecision,
    val revisionNo: Int,
    val subjectHash: String,
    val notes: String? = null,
)

/**
 * 대본 승인이 묶이는 해시. 연결 묶음이 있는 revision 은 `approval-script-v3`, 없으면 `approval-script-v1` 이다.
 * 규칙을 바꾸면 접두어를 올린다. 그러면 그 접두어로 저장된 승인은 모두 무효가 된다.
 *
 * revision ID 를 넣어, 다른 revision 에 내린 승인은 내용이 같아도 쓰지 못한다. 묶음 번호도 넣어, 앞의 연결로 되돌려도 다시
 * 검수한다. 묶음은 지워지지 않으므로 v3 가 된 revision 이 v1 로 돌아가지 않는다.
 *
 * [evidenceApprovalId] 는 묶음이 고정한 조사 회차의 지금 유효한 근거 승인이다. 근거를 다시 승인하면 ID 가 달라 대본도 다시
 * 승인한다. 없으면 이름째 빼고, 그 해시로는 반려만 한다([approvableWith]). 묶음이 없으면 보지 않는다.
 */
fun scriptSubjectHash(revision: RevisionSummary, evidenceApprovalId: UUID?): String {
    val script = arrayOf("revisionId", "${revision.id}", "contentHash", revision.contentHash)
    val claims = revision.claims ?: return stableHash("approval-script-v1", *script)
    val evidence = evidenceApprovalId?.let { arrayOf("evidenceApprovalId", "$it") }.orEmpty()
    return stableHash(
        "approval-script-v3", *script, "claimSetNo", "${claims.setNo}", "claimLinksHash", claims.linksHash, *evidence,
    )
}

/** 연결 묶음이 있는 대본은 유효한 근거 승인이 있어야 승인할 수 있고, 있던 승인도 그동안만 유효하다. */
fun RevisionSummary.approvableWith(evidenceApprovalId: UUID?): Boolean = claims == null || evidenceApprovalId != null
