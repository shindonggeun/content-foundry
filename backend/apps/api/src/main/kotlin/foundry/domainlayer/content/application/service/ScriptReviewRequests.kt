package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 검수를 요청한 뒤의 콘텐츠. */
class RequestedScriptReview(val contentId: UUID, val revisionId: UUID, val state: ContentState, val version: Int)

/**
 * 대본 검수의 요청. 콘텐츠를 [ContentState.AWAITING_SCRIPT_REVIEW] 로 옮기기만 한다. 승인이 아니므로 근거 승인이나 음성 설정이
 * 갖춰졌는지는 보지 않는다. [ScriptApprovals] 가 승인할 때 보지만, 근거 승인은 주장 연결이 있는 대본에서만 본다(ADR-091).
 */
@Service
class ScriptReviewRequests(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val contents: ContentStore,
    private val approvals: ScriptApprovals,
    private val audit: AuditStore,
) {
    /**
     * [revisionNo] 와 [subjectHash] 는 요청하는 사람이 본 대본의 값이다. 이미 검수를 기다리면 아무것도 쓰지 않고 지금 콘텐츠를
     * 답한다. 같은 요청이 다시 오면 처음의 응답을 돌려준다.
     * @throws ResourceNotFoundException revision 이 없거나 채널의 멤버가 아니다
     * @throws ActionNotAllowedException 멤버지만 콘텐츠를 편집할 권한이 없다
     * @throws ApprovalStaleException 현재 revision 이 아니거나 본 버전, 해시가 지금과 다르다
     * @throws ContentStateConflictException 검수를 지났거나 끝난 콘텐츠다. 보관했으면 [ContentStore.requireActiveTarget] 이 거절한다
     */
    @Transactional
    fun request(
        actor: Actor,
        revisionId: UUID,
        revisionNo: Int,
        subjectHash: String,
        request: IdempotentRequest,
        traceId: String,
        respond: (RequestedScriptReview) -> StoredResponse,
    ): StoredResponse {
        val found = contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()
        val channelId = found.channelId
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            respond(move(actor, channelId, found.id, revisionId, revisionNo, subjectHash, traceId))
        }
    }

    private fun move(
        actor: Actor, channelId: UUID, contentId: UUID, revisionId: UUID, revisionNo: Int, subjectHash: String, traceId: String,
    ): RequestedScriptReview {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        // 잠금을 기다리는 사이 역할이 바뀌었을 수 있다
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        val revision = content.currentRevision?.takeIf { it.id == revisionId } ?: throw ApprovalStaleException()
        if (revisionNo != revision.revisionNo || subjectHash != approvals.subject(channelId, revision).hash) {
            throw ApprovalStaleException()
        }
        val next = content.state.afterReviewRequest() ?: throw ContentStateConflictException(content.state)
        // 콘텐츠의 상태만 바꿀 때는 보관을 막는 트리거가 없다
        contents.requireActiveTarget(channelId, content.id)
        if (content.state == next) return RequestedScriptReview(content.id, revision.id, next, content.version)
        contents.changeState(content, next)
        audit.record(
            AuditEvent(actor.userId, channelId, "SCRIPT_REVIEW_REQUESTED", "CONTENT_REVISION", revision.id, traceId),
        )
        return RequestedScriptReview(content.id, revision.id, next, content.version + 1)
    }
}
