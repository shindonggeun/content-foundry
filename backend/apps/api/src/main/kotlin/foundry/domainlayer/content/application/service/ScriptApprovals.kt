package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ApprovedEvidence
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.ScriptApprovalStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovedProductionSettings
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.domainlayer.content.domain.model.approvableWith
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
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

private const val HISTORY_LIMIT = 100

/** [items] 는 마지막 결정부터다. [effective] 는 지금 유효한 승인이고 없으면 null. */
class ScriptApprovalHistory(val items: List<ScriptApproval>, val effective: ScriptApproval?)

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
     * 결정을 기록하고 콘텐츠를 다음 상태로 옮긴다. 근거는 잠그지 않으므로, 근거를 읽은 뒤 커밋하기 전에 근거 승인이 끝나면 대본의
     * 승인은 남지만 유효하지 않다.
     * @throws ResourceNotFoundException revision 이 없거나 채널의 멤버가 아니다
     * @throws ApprovalStaleException 현재 revision 이 아니거나 검수할 때 본 버전, 해시가 지금과 다르다. 연결한 조사 회차의 유효한
     *   근거 승인 없이 승인하려 한 것도 같다. 반려는 받는다
     * @throws ContentStateConflictException 대본 검수를 기다리는 상태가 아니다
     * @throws UnprocessableRequestException 지금 제작 설정으로 승인하면 음성을 얻을 수 없다. 반려는 보지 않는다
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
        val channelId = found.channelId
        access.require(actor, channelId, ChannelAction.APPROVE_SCRIPT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val content = contents.lock(channelId, found.id) ?: throw ResourceNotFoundException()
            // 같은 키의 앞 요청이나 위의 잠금을 기다리는 사이 권한이 회수됐으면 저장하지 않고 대본의 상태도 알리지 않는다
            access.require(actor, channelId, ChannelAction.APPROVE_SCRIPT)
            val revision = content.currentRevision?.takeIf { it.id == revisionId } ?: throw ApprovalStaleException()
            val evidenceId = findEvidence(channelId, revision)
            val hash = scriptSubjectHash(revision, evidenceId)
            if (reviewed.revisionNo != revision.revisionNo || reviewed.subjectHash != hash) throw ApprovalStaleException()
            if (reviewed.decision == ApprovalDecision.APPROVE && !revision.approvableWith(evidenceId)) throw ApprovalStaleException()
            val next = content.state.afterScriptDecision(reviewed.decision)
                ?: throw ContentStateConflictException(content.state)
            // 저장할 때 DB 도 거절하지만, 보관한 대상에 설정을 고치라고 먼저 답하지 않게 한다
            contents.requireActiveTarget(channelId, content.id)
            val snapshot = when (reviewed.decision) {
                ApprovalDecision.APPROVE -> approvableSettings(actor, channelId)
                ApprovalDecision.REJECT -> null
            }
            val approval = approvals.append(
                channelId, revision, hash, reviewed.decision, reviewed.notes, actor.userId, traceId, snapshot,
            )
            contents.changeState(content, next)
            val action = when (reviewed.decision) {
                ApprovalDecision.APPROVE -> "SCRIPT_APPROVED"
                ApprovalDecision.REJECT -> "SCRIPT_REJECTED"
            }
            audit.record(AuditEvent(actor.userId, channelId, action, "CONTENT_REVISION", revision.id, traceId))
            respond(approval)
        }
    }

    /** @throws ResourceNotFoundException revision 이 없거나 채널의 멤버가 아니다 */
    fun list(actor: Actor, revisionId: UUID): ScriptApprovalHistory {
        val channelId = find(actor, revisionId).channelId
        val items = approvals.findByRevision(channelId, revisionId, HISTORY_LIMIT)
        return ScriptApprovalHistory(items, items.effective(channelId))
    }

    /** [revision] 을 지금 검수할 때의 해시. 조회가 검수할 사람에게 준다. 이 값으로 승인까지 할 수 있다는 뜻은 아니다. */
    fun subjectHash(channelId: UUID, revision: RevisionSummary): String =
        scriptSubjectHash(revision, findEvidence(channelId, revision))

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
        approvals.findByRevision(channelId, revisionId, limit = 1).effective(channelId)

    /** 승인에 고정할 지금의 제작 설정. 검사한 값과 저장하는 값이 같도록 한 번만 읽는다. */
    private fun approvableSettings(actor: Actor, channelId: UUID): ApprovedProductionSettings {
        val current = settings.get(actor, channelId)
        current.values.voiceProblem()?.let { throw UnprocessableRequestException(mapOf("revisionId" to it)) }
        return ApprovedProductionSettings(current.version, current.values, current.zoneId, current.usingDefaults)
    }

    private fun find(actor: Actor, revisionId: UUID): Content =
        contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()

    /** 연결이 고정한 조사 회차의 지금 유효한 근거 승인. 연결 묶음이 없으면 묻지 않는다. */
    private fun findEvidence(channelId: UUID, revision: RevisionSummary): UUID? =
        revision.claims?.let { evidence.findEffectiveId(channelId, it.topicId, it.researchRevision) }

    /**
     * 유효한지는 여기서만 정한다. 콘텐츠의 상태는 보지 않는다. 마지막 결정부터 읽은 목록을 받는다.
     *
     * 근거 승인은 목록을 읽은 뒤에 묻는다. 무효가 된 근거 승인은 돌아오지 않으므로, 이때 유효하면 목록을 읽은 때에도 유효했다.
     */
    private fun List<ScriptApproval>.effective(channelId: UUID): ScriptApproval? {
        val last = firstOrNull()?.takeIf { it.onCurrentRevision && it.decision == ApprovalDecision.APPROVE } ?: return null
        val evidenceId = findEvidence(channelId, last.revision)
        return last.takeIf {
            it.revision.approvableWith(evidenceId) && it.subjectHash == scriptSubjectHash(it.revision, evidenceId)
        }
    }
}
