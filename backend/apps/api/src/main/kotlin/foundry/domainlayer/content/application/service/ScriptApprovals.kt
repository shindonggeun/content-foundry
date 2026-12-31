package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.content.application.port.out.ApprovedEvidence
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.ScriptApprovalStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovedProductionSettings
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.ReapprovalReason
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.domainlayer.content.domain.model.ScriptSubject
import foundry.domainlayer.content.domain.model.approvableWith
import foundry.domainlayer.content.domain.model.reapprovalReason
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

private const val HISTORY_LIMIT = 100

/** [items] 는 마지막 결정부터다. [effective] 는 지금 유효한 승인이고 없으면 null. [reapproval] 은 지금 다시 검수할 수 있을 때만 있다. */
class ScriptApprovalHistory(
    val items: List<ScriptApproval>,
    val effective: ScriptApproval?,
    val reapproval: ScriptReapproval?,
)

/**
 * 다시 승인하면 [settings] 가 고정된다. 검수자가 보는 음성과 돌려보낼 버전이 어긋나지 않게 한 번 읽은 값으로 함께 답한다.
 * [problem] 은 지금 승인하지 못하는 이유다. 없으면 null.
 */
class ScriptReapproval(val reason: ReapprovalReason, val settings: ProductionSettings, val problem: String?)

/** 대본과 장면의 승인. API 와 worker 가 같은 판정을 쓰므로 역할에 묶지 않는다. */
@Service
class ScriptApprovals(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val contents: ContentStore,
    private val approvals: ScriptApprovalStore,
    private val settings: ProductionSettingsService,
    private val audit: AuditStore,
    private val evidence: ApprovedEvidence,
) {
    /**
     * 권한을 확인하고 [record] 를 한 번만 커밋한다. 같은 요청이 다시 오면 처음의 응답을 돌려준다.
     * 같은 빈의 [record] 는 프록시를 거치지 않으므로 여기서 연 트랜잭션에서 실행된다.
     * @throws ResourceNotFoundException revision 이 없거나 채널의 멤버가 아니다
     */
    @Transactional
    fun decide(
        actor: Actor,
        revisionId: UUID,
        reviewed: NewScriptDecision,
        request: IdempotentRequest,
        traceId: String,
        respond: (ScriptApproval) -> StoredResponse,
    ): StoredResponse {
        val found = find(actor, revisionId)
        access.require(actor, found.channelId, ChannelAction.APPROVE_SCRIPT)
        return requests.run(RequestScope(actor.userId, found.channelId), request) {
            respond(record(actor, found.channelId, found.id, revisionId, reviewed, traceId))
        }
    }

    /**
     * 결정을 기록하고 콘텐츠를 다음 상태로 옮긴다. 첫 승인과 재승인이 모두 여기를 거친다. 검수를 지난 대본도 [reapprovalReason] 이
     * 있으면 고치지 않고 다시 결정한다(ADR-080). 앞의 승인으로 만든 작업은 건드리지 않는다. 승인 ID 가 달라져 worker 가 수락할 때와
     * 외부에 보내기 직전에 멈춘다.
     *
     * 부르는 쪽의 트랜잭션에서 실행하고, 그 트랜잭션이 되돌아가면 결정, 상태, 감사가 함께 사라진다. 여기서 던진 예외를 잡아도 그
     * 트랜잭션은 커밋되지 않는다. [actor] 는 결정한 사람으로 남는다. 부르는 쪽이 지킬 것은 셋이다.
     * - 멱등 키를 보지 않으므로 자기 멱등 기록 안에서 부른다.
     * - [NewScriptDecision.productionSettingsVersion] 과 [NewScriptDecision.lastDecision] 에는 사람이 본 값을 넣는다. 지금 값을 읽어
     *   채우면 비교하는 뜻이 없고, null 이면 비교하지 않는다.
     * - 콘텐츠를 잠근 채 끝나므로 같은 트랜잭션에서 예산 계정을 잠그지 않는다. worker 의 예약은 계정을 먼저 잠가 교착할 수 있다.
     * @throws ActionNotAllowedException 멤버지만 대본을 승인할 권한이 없다
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니거나 [actor] 가 채널의 멤버가 아니다
     * @throws ApprovalStaleException 현재 revision 이 아니거나 검수할 때 본 버전, 해시, 제작 설정이 지금과 다르다. 연결한 조사 회차의
     *   유효한 근거 승인 없이 승인하거나, 본 뒤에 내린 결정을 모르고 승인하려 한 것도 같다. 이 둘은 반려면 받는다
     * @throws ContentStateConflictException 대본 검수를 기다리지도, 다시 검수할 수도 없다
     * @throws UnprocessableRequestException 지금 제작 설정으로 승인하면 음성을 얻을 수 없다. 반려는 보지 않는다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(
        actor: Actor,
        channelId: UUID,
        contentId: UUID,
        revisionId: UUID,
        reviewed: NewScriptDecision,
        traceId: String,
    ): ScriptApproval {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        // 잠금을 기다리는 사이 역할이 바뀌었을 수 있다
        access.require(actor, channelId, ChannelAction.APPROVE_SCRIPT)
        val revision = content.currentRevision?.takeIf { it.id == revisionId } ?: throw ApprovalStaleException()
        // 해시와 앞의 승인을 같은 근거로 판정하게 한 번만 읽는다
        val evidenceId = findEvidence(channelId, revision)
        val hash = scriptSubjectHash(revision, evidenceId)
        if (reviewed.revisionNo != revision.revisionNo || reviewed.subjectHash != hash) throw ApprovalStaleException()
        val approve = reviewed.decision == ApprovalDecision.APPROVE
        if (approve && !revision.approvableWith(evidenceId)) throw ApprovalStaleException()
        // 비교, 검사, 저장이 같은 값을 보게 한 번만 읽는다
        val current = settings.get(actor, channelId)
        val seen = reviewed.productionSettingsVersion
        if (seen != null && seen != current.version) throw ApprovalStaleException()
        val last = approvals.findByRevision(channelId, revisionId, limit = 1)
        val seenLast = reviewed.lastDecision
        // 반려는 제작을 열지 않고 SCRIPT_READY 로 돌릴 뿐이라 막지 않는다
        if (approve && seenLast != null && seenLast.id != last.firstOrNull()?.id) throw ApprovalStaleException()
        val effective = last.effective(evidenceId)
        val again = content.reapprovalReason(effective, current.values)
        // 본 설정을 보내지 않으면 재승인을 모르는 화면이거나 두 번 누른 승인이다. 이미 검수를 지났다고 답한다
        if (approve && again != null && seen == null) throw ContentStateConflictException(content.state)
        val next = content.state.afterScriptDecision(reviewed.decision, again)
            ?: throw ContentStateConflictException(content.state)
        // 저장할 때 DB 도 거절하지만, 보관한 대상에 설정을 고치라고 먼저 답하지 않게 한다
        contents.requireActiveTarget(channelId, content.id)
        val snapshot = if (approve) current.approvable() else null
        val approval = approvals.append(
            channelId, revision, hash, reviewed.decision, reviewed.notes, actor.userId, traceId, snapshot,
        )
        contents.changeState(content, next)
        val action = when {
            !approve -> "SCRIPT_REJECTED"
            again == null -> "SCRIPT_APPROVED"
            else -> "SCRIPT_REAPPROVED"
        }
        val details = again?.let { mapOf("reapprovalReason" to it.name) }.orEmpty()
        audit.record(AuditEvent(actor.userId, channelId, action, "CONTENT_REVISION", revision.id, traceId, details))
        return approval
    }

    /**
     * 여러 문장으로 읽으므로 한 시점의 값을 본다. 나뉘면 사이에 끝난 승인이나 편집 때문에 다시 검수할 수 있다고 잘못 답한다.
     * @throws ResourceNotFoundException revision 이 없거나 채널의 멤버가 아니다
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(actor: Actor, revisionId: UUID): ScriptApprovalHistory {
        val content = find(actor, revisionId)
        val items = approvals.findByRevision(content.channelId, revisionId, HISTORY_LIMIT)
        // 지난 revision 은 유효한 승인이 없고 결정할 수도 없다
        val revision = content.currentRevision?.takeIf { it.id == revisionId } ?: return ScriptApprovalHistory(items, null, null)
        val evidenceId = findEvidence(content.channelId, revision)
        val effective = items.effective(evidenceId)
        val current = settings.get(actor, content.channelId)
        val reapproval = content.reapprovalReason(effective, current.values)?.let { reason ->
            // 결정이 거절하는 순서와 같다
            val problem = "연결한 조사 회차에 유효한 근거 승인이 없습니다".takeIf { !revision.approvableWith(evidenceId) }
            ScriptReapproval(reason, current, problem ?: current.values.voiceProblem())
        }
        return ScriptApprovalHistory(items, effective, reapproval)
    }

    /** [revision] 을 지금 검수할 때의 대상. 조회가 검수할 사람에게 준다. 이 값으로 승인까지 할 수 있다는 뜻은 아니다. */
    fun subject(channelId: UUID, revision: RevisionSummary): ScriptSubject =
        findEvidence(channelId, revision).let { ScriptSubject(scriptSubjectHash(revision, it), it) }

    /**
     * 콘텐츠의 지금 유효한 승인. 승인이 필요한 작업을 만드는 쪽이 같은 트랜잭션에서 먼저 부른다.
     * 콘텐츠를 잠그므로 커밋할 때까지 편집, 연결 변경, 대본의 다른 결정은 끼어들지 못한다. 근거는 잠그지 않아 근거의 반려, 새 조사
     * 회차, 원문 읽기는 끼어들 수 있고 만료도 지난다. 그래서 worker 가 수락할 때와 외부에 보내기 직전에 [findEffective] 로
     * 다시 본다. 콘텐츠의 상태는 보지 않으므로 부르는 쪽이 확인한다.
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니다
     * @throws ApprovalStaleException 유효한 승인이 없다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireEffective(channelId: UUID, contentId: UUID): ScriptApproval {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        return content.currentRevision?.let { findEffective(channelId, it.id) } ?: throw ApprovalStaleException()
    }

    /** revision 의 지금 유효한 승인. 없으면 null. 아무것도 잠그지 않으므로 읽은 뒤에 바뀔 수 있다. */
    fun findEffective(channelId: UUID, revisionId: UUID): ScriptApproval? =
        approvals.findByRevision(channelId, revisionId, limit = 1).let { last ->
            last.effective(last.firstOrNull()?.let { findEvidence(channelId, it.revision) })
        }

    /** 승인에 고정할 제작 설정. */
    private fun ProductionSettings.approvable(): ApprovedProductionSettings {
        values.voiceProblem()?.let { throw UnprocessableRequestException(mapOf("revisionId" to it)) }
        return ApprovedProductionSettings(version, values, zoneId, usingDefaults)
    }

    private fun find(actor: Actor, revisionId: UUID): Content =
        contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()

    /** 연결이 고정한 조사 회차의 지금 유효한 근거 승인. 연결 묶음이 없으면 묻지 않는다. */
    private fun findEvidence(channelId: UUID, revision: RevisionSummary): UUID? =
        revision.claims?.let { evidence.findEffectiveId(channelId, it.topicId, it.researchRevision) }

    /**
     * 유효한지는 여기서만 정한다. 콘텐츠의 상태는 보지 않는다. 마지막 결정부터 읽은 목록을 받는다. [evidenceId] 는 그
     * revision 의 [findEvidence] 다.
     *
     * 근거 승인은 목록을 읽은 뒤에 묻거나, 콘텐츠를 잠갔거나 한 시점만 보는 트랜잭션에서 묻는다. 무효가 된 근거 승인은 돌아오지 않으므로, 이때 유효하면 목록을 읽은 때에도 유효했다.
     * 조건을 더하면 [record] 의 승인과 [ScriptReapproval.problem] 에도 같은 조건을 넣는다. 빠지면 저장하자마자 무효인 승인을 되풀이해 받는다.
     */
    private fun List<ScriptApproval>.effective(evidenceId: UUID?): ScriptApproval? = firstOrNull()?.takeIf {
        it.onCurrentRevision && it.decision == ApprovalDecision.APPROVE && it.revision.approvableWith(evidenceId) &&
            it.subjectHash == scriptSubjectHash(it.revision, evidenceId)
    }
}
