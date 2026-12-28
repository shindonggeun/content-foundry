package foundry.application.conversation

import foundry.application.ActionNotAllowedException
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
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/** 가져온 답변을 만든 서비스. 사용자가 고른 값이고 확인하지 않는다. */
enum class ImportedFrom { CHATGPT, GEMINI, OTHER }

/** 외부 서비스에 부탁할 답의 모양. [JSON] 이면 가져올 때 객체 하나가 있어야 한다. */
enum class AnswerFormat { TEXT, JSON }

/**
 * [question] 은 답변 글을 받지 못한 마지막 질문이다. 있으면 [text] 가 이 글로 끝나고, 없으면 요청 글을 뒤에 붙인다.
 * [omittedMessages] 는 넣지 않은 앞 메시지 수이고 [question] 의 묶음은 세지 않는다.
 */
class PromptExport(val text: String, val question: String?, val omittedMessages: Int)

interface ImportedTurnStore {
    /**
     * 질문과 끝난 답변을 이어 붙이고 답변 ID 를 돌려준다. [ConversationStore.lock] 으로 읽은 [conversation] 만 받는다.
     * [title] 은 대화에 제목이 없을 때만 채운다.
     */
    fun append(
        conversation: Conversation,
        question: String,
        title: String,
        answer: String,
        importedFrom: ImportedFrom,
    ): UUID
}

/**
 * 공급사를 쓸 수 없을 때 사람이 프롬프트를 옮기고, 다른 서비스에서 받은 답변으로 대화를 잇는다(ADR-054).
 * 공급사를 부르지 않고 연결과 한도도 보지 않는다. 가져온 글은 저장할 뿐 해석해 행동하지 않는다.
 */
@Service
@Profile("api")
class ManualAnswerService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val transactions: TransactionOperations,
    private val conversations: ConversationStore,
    private val imports: ImportedTurnStore,
    private val audit: AuditStore,
) {
    /**
     * 대화를 읽을 수 있는 멤버면 내보낼 수 있다. 공급사에 보낼 때와 같은 범위의 글만 담는다.
     *
     * @throws AnswerInProgressException 받는 중인 답변이 있다. 반쯤 받은 글을 담지 않는다
     */
    fun export(actor: Actor, conversationId: UUID, format: AnswerFormat): PromptExport {
        conversations.findByMember(conversationId, actor.userId) ?: throw ResourceNotFoundException()
        conversations.expireStale(conversationId)
        val recent = conversations.findMessages(conversationId, before = null, MAX_CONTEXT_MESSAGES)
        val last = recent.firstOrNull()
        if (last?.answer?.state == AnswerState.STREAMING) throw answerInProgress()
        val question = if (last?.text?.isEmpty() == true) recent[1].text else null
        // 창의 마지막은 이번 요청이다. 요청이 없으면 앞 대화가 창을 다 쓴다
        val context = contextWindow(recent, question.orEmpty()).dropLast(1)
        val earlier = (last?.seq ?: 0) - if (question == null) 0 else 2
        val marker = freshMarker(context.map { it.text } + question.orEmpty())
        return PromptExport(exportText(context, question, format, marker), question, earlier - context.size)
    }

    /**
     * 질문과 답변을 한 쌍으로 잇는다. 같은 질문이 실패로 남아 있어도 그 쌍은 고치지 않는다.
     * [answer] 는 [normalizeImported] 를 거쳐 [importedProblem] 이 없는 글이다.
     *
     * @throws ActionNotAllowedException 대화를 만든 사람이 아니다. 가져온 글은 다음 메시지의 문맥으로 만든 사람의 구독을 지나 나간다
     * @throws AnswerInProgressException 앞 답변이 끝나지 않았다
     * @throws UnprocessableRequestException [AnswerFormat.JSON] 인데 JSON 객체 하나를 찾지 못했다
     */
    fun importAnswer(
        actor: Actor,
        conversationId: UUID,
        importedFrom: ImportedFrom,
        question: String,
        answer: String,
        format: AnswerFormat,
        request: IdempotentRequest,
        traceId: String,
    ): Turn {
        val conversation = conversations.findByMember(conversationId, actor.userId) ?: throw ResourceNotFoundException()
        val channelId = conversation.channelId
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        if (conversation.createdBy != actor.userId) throw ActionNotAllowedException()
        conversations.expireStale(conversationId)

        val stored = transactions.execute {
            requests.run(RequestScope(actor.userId, channelId), request) {
                if (format == AnswerFormat.JSON) requireJsonObject(answer)
                val locked = conversations.lock(conversationId)
                if (conversations.hasStreamingAnswer(conversationId)) throw answerInProgress()
                val answerId = imports.append(locked, question, titleOf(question), answer, importedFrom)
                audit.record(
                    AuditEvent(
                        actor.userId, channelId, "ANSWER_IMPORTED", "CONVERSATION_MESSAGE", answerId, traceId,
                        mapOf("importedFrom" to importedFrom.name),
                    ),
                )
                // 글을 한 번 더 남기지 않는다. 처음 요청과 재전송 모두 이 ID 로 저장된 쌍을 읽는다
                StoredResponse(201, answerId.toString())
            }
        }
        return conversations.findTurn(conversationId, UUID.fromString(checkNotNull(stored).body))
    }

    private fun requireJsonObject(answer: String) {
        val search = findJsonObject(answer)
        if (search is JsonSearch.Missing) throw UnprocessableRequestException(mapOf("answer" to search.reason))
    }

    private fun answerInProgress() = AnswerInProgressException("앞 답변이 아직 끝나지 않았습니다")
}
