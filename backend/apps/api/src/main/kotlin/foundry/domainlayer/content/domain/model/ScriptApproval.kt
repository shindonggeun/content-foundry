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

/** 검수하면서 본 그 revision 의 마지막 결정. [id] 가 null 이면 아직 결정이 없는 것을 봤다. */
class SeenDecision(val id: UUID?)

/**
 * 검수한 사람이 보낸 결정. [revisionNo], [subjectHash], [productionSettingsVersion] 은 검수할 때 본 값이다.
 * 제작 설정의 버전은 보내지 않을 수 있지만, 검수를 지난 대본을 다시 승인할 때는 있어야 한다.
 * [lastDecision] 이 null 이면 무엇을 봤는지 보내지 않은 것이라 비교하지 않는다.
 */
class NewScriptDecision(
    val decision: ApprovalDecision,
    val revisionNo: Int,
    val subjectHash: String,
    val notes: String? = null,
    val productionSettingsVersion: Int? = null,
    val lastDecision: SeenDecision? = null,
)

/** 검수를 지난 대본을 고치지 않고 다시 검수할 수 있는 까닭. `contracts/openapi.yaml` 의 `ScriptReapproval.reason` 과 같다. */
enum class ReapprovalReason {
    /** 유효한 승인이 없다. 승인도 반려도 받는다. */
    NO_EFFECTIVE_APPROVAL,

    /** 유효한 승인이 있지만 지금 설정의 음성 방식이나 음색이 승인할 때와 다르다. 승인만 받는다. */
    VOICE_CHANGED,
}

/**
 * 지금 다시 검수할 수 있는 까닭. 없으면 null. 검수자가 보는 조회와 결정이 이 함수를 함께 쓴다.
 * [effective] 는 현재 revision 의 유효한 승인, [current] 는 채널의 지금 제작 설정이다.
 */
fun Content.reapprovalReason(effective: ScriptApproval?, current: ProductionSettingsValues): ReapprovalReason? = when {
    archivedAt != null || !state.canReviewScriptAgain() -> null
    effective == null -> ReapprovalReason.NO_EFFECTIVE_APPROVAL
    !current.hasSameVoice(effective.productionSettings?.values) -> ReapprovalReason.VOICE_CHANGED
    else -> null
}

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

/** 검수할 대상. [evidenceApprovalId] 는 [hash] 에 넣은 값이라 둘이 어긋나지 않는다. */
class ScriptSubject(val hash: String, val evidenceApprovalId: UUID?)

/** 연결 묶음이 있는 대본은 유효한 근거 승인이 있어야 승인할 수 있고, 있던 승인도 그동안만 유효하다. */
fun RevisionSummary.approvableWith(evidenceApprovalId: UUID?): Boolean = claims == null || evidenceApprovalId != null
