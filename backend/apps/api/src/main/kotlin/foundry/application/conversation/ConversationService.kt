package foundry.application.conversation

import foundry.application.ResourceNotFoundException
import foundry.application.UnprocessableRequestException
import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import foundry.application.auth.Actor
import foundry.application.channel.ChannelAccess
import foundry.application.channel.ChannelAction
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.IdempotentRequests
import foundry.application.idempotency.RequestScope
import foundry.application.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class ConversationPage(val items: List<Conversation>, val next: ConversationPosition?)

/** [messages] 는 오래된 순이고, [nextBefore] 는 더 앞쪽을 읽을 `seq` 다. 더 없으면 null. */
class ConversationDetail(val conversation: Conversation, val messages: List<Message>, val nextBefore: Int?)

/** 메시지를 보내는 것은 [AnswerService] 가 한다. */
@Service
class ConversationService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val conversations: ConversationStore,
    private val audit: AuditStore,
) {
    @Transactional
    fun create(
        actor: Actor,
        channelId: UUID,
        contentId: UUID?,
        title: String?,
        request: IdempotentRequest,
        traceId: String,
        respond: (Conversation) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            // 다른 채널의 콘텐츠인지 없는 콘텐츠인지 구분하지 않는다(ADR-020)
            val created = conversations.insert(UUID.randomUUID(), channelId, contentId, title, actor.userId)
                ?: throw UnprocessableRequestException(mapOf("contentId" to "이 채널의 콘텐츠가 아닙니다"))
            audit.record(AuditEvent(actor.userId, channelId, "CONVERSATION_CREATED", "CONVERSATION", created.id, traceId))
            respond(created)
        }
    }

    fun list(
        actor: Actor,
        channelId: UUID,
        contentId: UUID?,
        after: ConversationPosition?,
        limit: Int,
    ): ConversationPage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = conversations.findByChannel(channelId, contentId, after, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return ConversationPage(items, last?.let { ConversationPosition(it.createdAt, it.id) })
    }

    /** 최근 메시지부터 [limit] 개. [before] 가 있으면 그 `seq` 보다 앞쪽을 읽는다. */
    fun get(actor: Actor, conversationId: UUID, before: Int?, limit: Int): ConversationDetail {
        val conversation = findReadable(actor, conversationId)
        conversations.expireStale(conversationId)
        val found = conversations.findMessages(conversationId, before, limit + 1)
        val messages = found.take(limit).reversed()
        return ConversationDetail(conversation, messages, messages.firstOrNull()?.seq?.takeIf { found.size > limit })
    }

    /**
     * 받는 중인 답변에 중지를 표시하고 지금 상태를 돌려준다. 스트리밍하는 쪽이 곧 끝내며, 완료가 먼저면 완료로 남는다.
     * 이미 끝났으면 바꾸지 않는다.
     */
    fun stop(actor: Actor, conversationId: UUID, messageId: UUID): Message {
        val conversation = findReadable(actor, conversationId)
        access.require(actor, conversation.channelId, ChannelAction.EDIT_CONTENT)
        conversations.expireStale(conversationId)
        conversations.requestStop(conversationId, messageId)
        return conversations.findMessage(conversationId, messageId)?.takeIf { it.answer != null }
            ?: throw ResourceNotFoundException()
    }

    private fun findReadable(actor: Actor, conversationId: UUID) =
        conversations.findByMember(conversationId, actor.userId) ?: throw ResourceNotFoundException()
}
