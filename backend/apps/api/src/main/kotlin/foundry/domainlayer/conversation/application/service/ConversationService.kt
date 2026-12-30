package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.conversation.domain.model.ConversationPosition
import foundry.domainlayer.conversation.domain.model.Message
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.WebActivity
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/** 답변 하나가 100,000자까지라 메시지 수만으로는 한 쪽의 크기를 막지 못한다. 느리게 읽는 연결마다 한 쪽이 메모리에 남는다. */
private const val MAX_PAGE_CHARS = 400_000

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
    private val searchLog: SearchLog,
    private val transactions: TransactionOperations,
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
        archived: Boolean = false,
        q: String? = null,
    ): ConversationPage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = conversations.findByChannel(channelId, contentId, after, limit + 1, archived, q)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return ConversationPage(items, last?.let { ConversationPosition(it.createdAt, it.id) })
    }

    @Transactional
    fun rename(actor: Actor, conversationId: UUID, title: String, traceId: String): Conversation {
        val channelId = editableChannel(actor, conversationId)
        val current = conversations.lock(conversationId)
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        if (current.title == title) return current
        val updated = conversations.rename(conversationId, title)
        audit.record(AuditEvent(actor.userId, channelId, "CONVERSATION_RENAMED", "CONVERSATION", conversationId, traceId))
        return updated
    }

    fun archive(actor: Actor, conversationId: UUID, archived: Boolean, traceId: String) {
        val channelId = editableChannel(actor, conversationId)
        // 중단된 답변의 만료 처리는 별도로 커밋한다. 접수와 같은 행을 잠근 뒤 진행 여부를 다시 읽는다.
        if (archived) conversations.expireStale(conversationId)
        transactions.executeWithoutResult {
            val current = conversations.lock(conversationId)
            access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
            if ((current.archivedAt != null) == archived) return@executeWithoutResult
            if (archived && conversations.hasStreamingAnswer(conversationId)) {
                throw AnswerInProgressException("답변을 받는 중입니다. 답변이 끝나면 대화를 보관하세요.")
            }
            conversations.setArchived(conversationId, archived)
            val event = if (archived) "CONVERSATION_ARCHIVED" else "CONVERSATION_RESTORED"
            audit.record(AuditEvent(actor.userId, channelId, event, "CONVERSATION", conversationId, traceId))
        }
    }

    private fun editableChannel(actor: Actor, conversationId: UUID): UUID {
        val conversation = findReadable(actor, conversationId)
        access.require(actor, conversation.channelId, ChannelAction.EDIT_CONTENT)
        if (conversation.createdBy != actor.userId) throw ActionNotAllowedException()
        return conversation.channelId
    }

    /** 최근 메시지부터 [limit] 개까지. 글이 길면 더 적다. [before] 가 있으면 그 `seq` 보다 앞쪽을 읽는다. */
    fun get(actor: Actor, conversationId: UUID, before: Int?, limit: Int): ConversationDetail {
        val conversation = findReadable(actor, conversationId)
        conversations.expireStale(conversationId)
        val messages = conversations.findMessages(conversationId, before, limit, MAX_PAGE_CHARS).reversed()
        // seq 는 1부터 빈칸 없이 이어진다
        return ConversationDetail(conversation, messages, messages.firstOrNull()?.seq?.takeIf { it > 1 })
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

    /** 답변이 검색하고 읽은 기록. 대화를 읽을 수 있으면 이것도 읽는다. */
    fun webActivity(actor: Actor, conversationId: UUID, messageId: UUID): WebActivity {
        findReadable(actor, conversationId)
        return searchLog.findByAnswer(conversationId, messageId) ?: throw ResourceNotFoundException()
    }

    private fun findReadable(actor: Actor, conversationId: UUID) =
        conversations.findByMember(conversationId, actor.userId) ?: throw ResourceNotFoundException()
}
