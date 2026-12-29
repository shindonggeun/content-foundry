package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentPosition
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.Revision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.contentHash
import foundry.domainlayer.content.domain.model.problems
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class ContentPage(val items: List<Content>, val next: ContentPosition?)

@Service
class ContentService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val topics: TopicStore,
    private val contents: ContentStore,
    private val audit: AuditStore,
) {
    /** 주제의 콘텐츠를 revision 없이 만든다. 한 주제에 여러 개를 만들 수 있고, 재전송은 멱등 키가 막는다. */
    @Transactional
    fun create(
        actor: Actor,
        topicId: UUID,
        request: IdempotentRequest,
        traceId: String,
        respond: (Content) -> StoredResponse,
    ): StoredResponse {
        val channelId = topics.findByMember(topicId, actor.userId)?.channelId ?: throw ResourceNotFoundException()
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val content = contents.insert(UUID.randomUUID(), topicId, ContentState.DRAFT)
                ?: throw UnprocessableRequestException(mapOf("topicId" to "보류하거나 반려한 주제입니다"))
            audit.record(AuditEvent(actor.userId, channelId, "CONTENT_CREATED", "CONTENT", content.id, traceId))
            respond(content)
        }
    }

    fun get(actor: Actor, contentId: UUID): Content =
        contents.findByMember(contentId, actor.userId) ?: throw ResourceNotFoundException()

    fun getRevision(actor: Actor, contentId: UUID, revisionNo: Int): Revision =
        contents.findRevisionByMember(contentId, revisionNo, actor.userId) ?: throw ResourceNotFoundException()

    fun list(actor: Actor, channelId: UUID, state: ContentState?, after: ContentPosition?, limit: Int): ContentPage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = contents.findByChannel(channelId, state, after, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return ContentPage(items, last?.let { ContentPosition(it.createdAt, it.id) })
    }

    /**
     * 편집할 수 있는 콘텐츠인지 본다. 본문을 읽기 전에 부르고, 읽는 동안 권한이 회수될 수 있어 [edit] 도 다시 확인한다.
     * @throws ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다
     */
    fun requireEditable(actor: Actor, contentId: UUID): Content =
        get(actor, contentId).also { access.require(actor, it.channelId, ChannelAction.EDIT_CONTENT) }

    /** 제목과 장면 전체를 [draft] 로 바꾼다. 거절하는 이유는 [addRevision] 과 같다. */
    @Transactional
    fun edit(actor: Actor, contentId: UUID, expectedVersion: Int, draft: RevisionDraft, traceId: String): Content {
        val channelId = requireEditable(actor, contentId).channelId
        return addRevision(channelId, contentId, expectedVersion, draft, actor.userId, traceId)
    }

    /**
     * 새 revision 을 저장하고 바뀐 콘텐츠를 돌려준다. 권한과 멱등은 부르는 쪽이 같은 트랜잭션에서 먼저 확인한다.
     *
     * 현재 revision 과 내용이 같으면 아무것도 쓰지 않는다. 다시 저장했다고 이전 승인이 무효가 되지 않게 한다.
     * @throws UnprocessableRequestException 저장할 수 없는 내용이다
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 콘텐츠가 바뀌었다
     * @throws ContentStateConflictException 새 revision 을 저장할 수 없는 상태다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun addRevision(
        channelId: UUID,
        contentId: UUID,
        expectedVersion: Int,
        draft: RevisionDraft,
        actorId: UUID,
        traceId: String,
    ): Content {
        draft.problems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        if (content.version != expectedVersion) throw VersionConflictException()
        val hash = contentHash(draft)
        if (content.currentRevision?.contentHash == hash) return content
        val state = content.state.afterNewRevision() ?: throw ContentStateConflictException(content.state)
        val updated = contents.appendRevision(content, draft, hash, state)
        val revisionId = checkNotNull(updated.currentRevision).id
        audit.record(AuditEvent(actorId, channelId, "CONTENT_REVISION_CREATED", "CONTENT_REVISION", revisionId, traceId))
        return updated
    }
}
