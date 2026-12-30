package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSource
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.conversation.domain.model.Turn
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/** [draft] 는 고른 답변을 바탕으로 편집한 대본이다. [sceneId] 가 있으면 답변에서 읽은 장면 하나만 바꾼다. */
class DraftPick(
    val messageId: UUID,
    val contentId: UUID,
    val sceneId: UUID? = null,
    val draft: RevisionDraft? = null,
)

/**
 * 사람이 고른 답변을 콘텐츠의 새 revision 으로 저장한다(ADR-067). 답변은 데이터로만 읽고 그 안의 지시를 따르지 않는다.
 * 공급사를 부르지 않고 작업과 승인을 만들지 않으며 대화도 바꾸지 않는다.
 */
@Service
@Profile("api")
class DraftService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val transactions: TransactionOperations,
    private val conversations: ConversationStore,
    private val contents: ContentService,
) {
    /** 큰 본문을 읽기 전에 먼저 권한을 본다. [save] 에서 다시 확인한다. */
    fun requireEditable(actor: Actor, conversationId: UUID) {
        access.require(actor, findConversation(actor, conversationId).channelId, ChannelAction.EDIT_CONTENT)
    }

    /**
     * 대화를 만든 사람이 아니어도 된다. [respond] 의 `created` 가 false 면 현재 revision 과 내용이 같아 저장하지 않은 것이다.
     *
     * @throws ResourceNotFoundException 대화가 없거나 채널의 멤버가 아니다
     * @throws ActionNotAllowedException 편집할 수 있는 역할이 아니다
     * @throws UnprocessableRequestException 고른 메시지, 콘텐츠, 장면이나 답변 속의 초안을 쓸 수 없다
     * @throws AnswerInProgressException 고른 답변을 아직 받는 중이다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 콘텐츠가 바뀌었다
     * @throws ContentStateConflictException 새 revision 을 저장할 수 없는 상태다
     */
    fun save(
        actor: Actor,
        conversationId: UUID,
        pick: DraftPick,
        expectedVersion: Int,
        request: IdempotentRequest,
        traceId: String,
        respond: (content: Content, created: Boolean) -> StoredResponse,
    ): StoredResponse {
        val conversation = findConversation(actor, conversationId)
        conversations.expireStale(conversationId)
        return transactions.execute {
            access.require(actor, conversation.channelId, ChannelAction.EDIT_CONTENT)
            requests.run(RequestScope(actor.userId, conversation.channelId), request) {
                val content = store(actor, conversation, pick, expectedVersion, traceId)
                respond(content, content.version != expectedVersion)
            }
        }
    }

    private fun findConversation(actor: Actor, conversationId: UUID): Conversation =
        conversations.findByMember(conversationId, actor.userId) ?: throw ResourceNotFoundException()

    private fun store(
        actor: Actor,
        conversation: Conversation,
        pick: DraftPick,
        expectedVersion: Int,
        traceId: String,
    ): Content {
        val turn = finishedTurn(conversation.id, pick.messageId)
        if (conversation.contentId != null && conversation.contentId != pick.contentId) {
            throw UnprocessableRequestException(mapOf("contentId" to "이 대화가 연결된 콘텐츠가 아닙니다"))
        }
        if (pick.draft != null && turn.answer.text.isBlank()) {
            throw UnprocessableRequestException(mapOf("answer" to "고른 답변에 글이 없습니다"))
        }
        val channelId = conversation.channelId
        val source = turn.toSource(conversation.id)
        val content = try {
            if (pick.sceneId == null) {
                val draft = pick.draft ?: draftIn(turn.answer.text)
                contents.addRevision(channelId, pick.contentId, expectedVersion, draft, actor.userId, traceId, source)
            } else {
                val scene = sceneIn(turn.answer.text)
                contents.replaceScene(
                    channelId, pick.contentId, expectedVersion, pick.sceneId, scene, actor.userId, traceId, source,
                )
            }
        } catch (_: ResourceNotFoundException) {
            null
        }
        // 같은 키의 앞 요청이나 콘텐츠의 잠금을 기다리는 사이 권한이 회수됐으면 저장한 것까지 롤백한다.
        // 여기를 지나면 위의 404 는 멤버가 아니어서가 아니라 이 채널의 콘텐츠가 아니어서 난 것이다
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        // 다른 채널의 콘텐츠인지 없는 콘텐츠인지 구분하지 않는다(ADR-020)
        return content ?: throw UnprocessableRequestException(mapOf("contentId" to "이 채널의 콘텐츠가 아닙니다"))
    }

    /** 끊긴 답변도 받은 글을 돌려준다. 초안이 온전한지는 읽어 봐야 안다. */
    private fun finishedTurn(conversationId: UUID, answerId: UUID): Turn {
        val answer = conversations.findMessage(conversationId, answerId)?.answer
            ?: throw UnprocessableRequestException(mapOf("messageId" to "이 대화의 답변이 아닙니다"))
        if (answer.state == AnswerState.STREAMING) throw AnswerInProgressException("고른 답변을 아직 받는 중입니다")
        return conversations.findTurn(conversationId, answerId)
    }

    private fun Turn.toSource(conversationId: UUID): RevisionSource {
        val from = checkNotNull(answer.answer)
        return RevisionSource(
            conversationId = conversationId,
            messageId = answer.id,
            templateId = question.template?.templateId,
            templateVersion = question.template?.version,
            provider = from.provider?.name,
            model = from.model,
            importedFrom = from.importedFrom?.name,
        )
    }
}
