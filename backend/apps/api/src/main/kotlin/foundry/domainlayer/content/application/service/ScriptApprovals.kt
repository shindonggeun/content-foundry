package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.ScriptApprovalStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovedProductionSettings
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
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
) {
    /**
     * 결정을 기록하고 콘텐츠를 다음 상태로 옮긴다.
     * @throws ResourceNotFoundException revision 이 없거나 채널의 멤버가 아니다
     * @throws ApprovalStaleException 현재 revision 이 아니거나 검수할 때 본 버전, 해시가 지금과 다르다
     * @throws ContentStateConflictException 대본 검수를 기다리는 상태가 아니다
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
            val revision = content.currentRevision?.takeIf { it.id == revisionId } ?: throw ApprovalStaleException()
            val hash = scriptSubjectHash(revision.id, revision.contentHash)
            if (reviewed.revisionNo != revision.revisionNo || reviewed.subjectHash != hash) throw ApprovalStaleException()
            val next = content.state.afterScriptDecision(reviewed.decision)
                ?: throw ContentStateConflictException(content.state)
            val snapshot = when (reviewed.decision) {
                ApprovalDecision.APPROVE -> settings.get(actor, channelId).let {
                    ApprovedProductionSettings(it.version, it.values, it.zoneId, it.usingDefaults)
                }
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
        val items = approvals.findByRevision(find(actor, revisionId).channelId, revisionId, HISTORY_LIMIT)
        return ScriptApprovalHistory(items, items.effective())
    }

    /**
     * 콘텐츠의 지금 유효한 승인. 승인이 필요한 작업을 만드는 쪽이 같은 트랜잭션에서 먼저 부른다.
     * 콘텐츠를 잠그므로 커밋할 때까지 편집이나 반려가 끼어들지 못한다. 콘텐츠의 상태는 보지 않으므로 부르는 쪽이 확인한다.
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니다
     * @throws ApprovalStaleException 유효한 승인이 없다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireEffective(channelId: UUID, contentId: UUID): ScriptApproval {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        return content.currentRevision?.let { findEffective(channelId, it.id) } ?: throw ApprovalStaleException()
    }

    /** revision 의 지금 유효한 승인. 없으면 null. 한 문장으로 읽고 잠그지 않으므로, 읽은 뒤에 바뀔 수 있다. */
    fun findEffective(channelId: UUID, revisionId: UUID): ScriptApproval? =
        approvals.findByRevision(channelId, revisionId, limit = 1).effective()

    private fun find(actor: Actor, revisionId: UUID): Content =
        contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()

    /** 유효한지는 여기서만 정한다. 콘텐츠의 상태는 보지 않는다. 마지막 결정부터 읽은 목록을 받는다. */
    private fun List<ScriptApproval>.effective(): ScriptApproval? = firstOrNull()?.takeIf {
        it.onCurrentRevision && it.decision == ApprovalDecision.APPROVE &&
            it.subjectHash == scriptSubjectHash(it.revisionId, it.contentHash)
    }
}
