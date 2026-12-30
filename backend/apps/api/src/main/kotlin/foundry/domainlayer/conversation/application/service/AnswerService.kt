package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.conversation.domain.model.MAX_CONTEXT_MESSAGES
import foundry.domainlayer.conversation.domain.model.MessageInput
import foundry.domainlayer.conversation.domain.model.ProviderPausedException
import foundry.domainlayer.conversation.domain.model.Question
import foundry.domainlayer.conversation.domain.model.Turn
import foundry.domainlayer.conversation.domain.model.contextWindow
import foundry.domainlayer.prompt.application.service.PromptComposer
import foundry.domainlayer.prompt.domain.model.TemplateRef
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.error.kinds
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID
import java.util.concurrent.Semaphore

/** 메시지를 접수하고, 처음 접수한 요청만 답변을 받는다. */
@Service
@Profile("api")
class AnswerService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val transactions: TransactionOperations,
    private val conversations: ConversationStore,
    private val prompts: PromptComposer,
    private val limits: TextLimitStore,
    private val provider: TextPort,
    private val streamer: AnswerStreamer,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 답변마다 요청 스레드를 하나씩 끝까지 쓴다. */
    private val slots = Semaphore(MAX_CONCURRENT_ANSWERS)

    /**
     * 메시지와 빈 답변을 커밋한 뒤 공급사를 부른다. 재전송이면 부르지 않고 저장된 상태만 보낸다.
     * 거절하는 예외는 모두 [client] 에 아무것도 쓰기 전에 던진다.
     *
     * @throws ActionNotAllowedException 대화를 만든 사람이 아니다. 다른 사람의 글이 연결한 사람의 구독으로 나가지 않게 한다
     * @throws AnswerInProgressException 앞 답변이 끝나지 않았거나 서버가 만드는 답변이 많다
     * @throws ProviderPausedException 공급사가 한도에 닿아 멈춰 있다
     * @throws UnprocessableRequestException 템플릿을 채울 수 없다
     * @throws VersionConflictException 채운 글이 미리 본 글과 다르다
     */
    fun send(
        actor: Actor,
        conversationId: UUID,
        input: MessageInput,
        request: IdempotentRequest,
        client: AnswerClient,
    ) {
        val conversation = conversations.findByMember(conversationId, actor.userId) ?: throw ResourceNotFoundException()
        access.require(actor, conversation.channelId, ChannelAction.EDIT_CONTENT)
        if (conversation.createdBy != actor.userId) throw ActionNotAllowedException()
        conversations.expireStale(conversationId)

        var reserved = false
        var accepted: Accepted? = null
        val stored = try {
            transactions.execute {
                requests.run(RequestScope(actor.userId, conversation.channelId), request) {
                    val locked = lockIdle(conversationId)
                    // 재전송은 여기까지 오지 않는다. 템플릿을 보관하거나 말투를 바꾼 뒤에도 저장된 상태를 받는다
                    val question = questionOf(locked, input)
                    // 재전송과 거절은 자리를 쓰지 않게 마지막에 잡는다
                    reserved = slots.tryAcquire()
                    if (!reserved) throw AnswerInProgressException("서버에서 만드는 답변이 많습니다. 잠시 뒤 다시 보내 주세요")
                    val new = append(locked, actor, question)
                    accepted = new
                    // 글을 한 번 더 남기지 않는다. 재전송은 이 ID 로 지금 상태를 읽는다
                    StoredResponse(200, new.turn.answer.id.toString())
                }
            }
        } catch (e: Throwable) {
            if (reserved) slots.release()
            throw e
        }
        val first = accepted ?: return replay(conversationId, checkNotNull(stored), client)
        try {
            streamer.stream(first.turn, first.request, client)
        } finally {
            slots.release()
        }
    }

    private fun lockIdle(conversationId: UUID): Conversation {
        val conversation = conversations.lockForNewTurn(conversationId)
        if (conversations.hasStreamingAnswer(conversationId)) {
            throw AnswerInProgressException("앞 답변이 아직 끝나지 않았습니다")
        }
        limits.remainingPause(provider.provider)?.let { throw ProviderPausedException(it) }
        return conversation
    }

    private fun questionOf(conversation: Conversation, input: MessageInput): Question = when (input) {
        is MessageInput.Text -> Question(input.text, titleOf(input.text), template = null)
        is MessageInput.Template -> {
            val prompt = prompts.compose(conversation.channelId, input.prompt)
            val template = prompt.template.summary
            Question(prompt.text, title = template.name, TemplateRef(template.id, template.version))
        }
    }

    private fun append(conversation: Conversation, actor: Actor, question: Question): Accepted {
        val recent = conversations.findMessages(conversation.id, before = null, MAX_CONTEXT_MESSAGES)
        val context = contextWindow(recent, question.text)
        val omitted = conversation.messageCount - (context.size - 1)
        val turn = conversations.appendTurn(conversation, question, provider.provider, provider.model, omitted)
        return Accepted(turn, TextRequest(actor.userId, UsePurpose.USER_REQUEST, INSTRUCTIONS, context))
    }

    private fun replay(conversationId: UUID, stored: StoredResponse, client: AnswerClient) {
        val turn = conversations.findTurn(conversationId, UUID.fromString(stored.body))
        try {
            client.accepted(turn)
            if (turn.answer.answer?.state != AnswerState.STREAMING) client.finished(turn.answer)
        } catch (e: Exception) {
            log.debug("저장된 답변을 받던 클라이언트가 끊겼습니다 cause={}", e.kinds())
        }
    }

    private class Accepted(val turn: Turn, val request: TextRequest)

    internal companion object {
        private const val MAX_CONCURRENT_ANSWERS = 8

        /** 내보내는 글([exportText])에도 넣는다. */
        const val INSTRUCTIONS =
            "당신은 한국어 콘텐츠 제작을 돕는 도우미입니다. 사용자의 언어로 간결하게 답합니다. " +
                "확인하지 못한 사실은 추측이라고 밝히고, 출처를 지어내지 않습니다."
    }
}

private const val AUTO_TITLE_CHARS = 50

/** 첫 줄의 앞부분. 제목은 한 줄이라 탭도 공백으로 바꾼다. */
internal fun titleOf(text: String): String {
    val line = text.lineSequence().first { it.isNotBlank() }.replace('\t', ' ').trim()
    if (line.codePointCount(0, line.length) <= AUTO_TITLE_CHARS) return line
    return line.substring(0, line.offsetByCodePoints(0, AUTO_TITLE_CHARS))
}

/** 멱등 재전송을 판별한 뒤에만 호출한다. 보관과 새 턴 접수는 같은 대화 행을 잠근다. */
internal fun ConversationStore.lockForNewTurn(id: UUID): Conversation {
    val current = lock(id)
    if (current.archivedAt != null) throw ContentStateConflictException("보관한 대화입니다. 보관을 해제한 뒤 다시 시도하세요.")
    return current
}
