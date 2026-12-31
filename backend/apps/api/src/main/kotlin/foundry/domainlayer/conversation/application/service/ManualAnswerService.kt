package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.conversation.domain.model.ImportedFrom
import foundry.domainlayer.conversation.domain.model.MAX_CONTEXT_MESSAGES
import foundry.domainlayer.conversation.domain.model.Turn
import foundry.domainlayer.conversation.domain.model.contextWindow
import foundry.domainlayer.conversation.domain.model.importedProblem
import foundry.domainlayer.conversation.domain.model.normalizeImported
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/** 부탁할 답의 모양. [TEXT] 가 아니면 가져올 때 그 모양의 JSON 객체 하나가 있어야 한다. */
enum class AnswerFormat {
    TEXT,
    JSON,

    /** `script-draft.schema.json` 의 객체. */
    SCRIPT_DRAFT,

    /** 그 스키마의 `$defs/scene` 객체. */
    SCENE_DRAFT,

    /** `research-draft.schema.json` 의 객체. */
    RESEARCH_DRAFT,
}

/**
 * [question] 은 답변 글을 받지 못한 마지막 질문이다. 있으면 [text] 가 이 글로 끝나고, 없으면 요청 글을 뒤에 붙인다.
 * [omittedMessages] 는 넣지 않은 앞 메시지 수이고 [question] 의 묶음은 세지 않는다.
 * [outputRule] 은 [text] 의 출력 형식에 적은 글이다. 앱에서 바로 물을 때 화면이 메시지 끝에 붙인다.
 */
class PromptExport(val text: String, val question: String?, val omittedMessages: Int, val outputRule: String)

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
        val text = exportText(context, question, format, marker)
        return PromptExport(text, question, earlier - context.size, outputRule(format))
    }

    /**
     * 답변을 가져올 수 있는 대화. 본문을 읽기 전에 부르고, 읽는 동안 권한이 회수될 수 있어 [importAnswer] 도 다시 확인한다.
     *
     * @throws ActionNotAllowedException 대화를 만든 사람이 아니다. 가져온 글은 다음 메시지의 문맥으로 만든 사람의 구독을 지나 나간다
     */
    fun findImportable(actor: Actor, conversationId: UUID): Conversation {
        val conversation = conversations.findByMember(conversationId, actor.userId) ?: throw ResourceNotFoundException()
        access.require(actor, conversation.channelId, ChannelAction.EDIT_CONTENT)
        if (conversation.createdBy != actor.userId) throw ActionNotAllowedException()
        return conversation
    }

    /**
     * 질문과 답변을 한 쌍으로 잇는다. 같은 질문이 실패로 남아 있어도 그 쌍은 고치지 않는다.
     * [answer] 는 받은 글 그대로이고, [normalizeImported] 를 거치면 [importedProblem] 이 없어야 한다.
     *
     * @throws AnswerInProgressException 앞 답변이 끝나지 않았다
     * @throws UnprocessableRequestException 답변에 [format] 의 객체 하나가 없다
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
        val channelId = findImportable(actor, conversationId).channelId
        conversations.expireStale(conversationId)
        val text = normalizeImported(answer)

        val stored = transactions.execute {
            requests.run(RequestScope(actor.userId, channelId), request) {
                requireFormat(text, format)
                val locked = conversations.lockForNewTurn(conversationId)
                if (conversations.hasStreamingAnswer(conversationId)) throw answerInProgress()
                val turn = conversations.appendImportedTurn(locked, question, titleOf(question), text, importedFrom)
                val answerId = turn.answer.id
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

    /** 저장한 답변은 고칠 수 없어, 초안으로 저장할 때 거절될 답변을 미리 거절한다. */
    private fun requireFormat(answer: String, format: AnswerFormat) {
        when (format) {
            AnswerFormat.TEXT -> Unit
            AnswerFormat.JSON -> jsonObjectIn(answer)
            AnswerFormat.SCRIPT_DRAFT -> draftIn(answer)
            AnswerFormat.SCENE_DRAFT -> sceneIn(answer)
            // 읽은 원문은 이 대화에 있고 인용은 저장할 때 견준다
            AnswerFormat.RESEARCH_DRAFT -> researchDraftIn(answer)
        }
    }

    private fun answerInProgress() = AnswerInProgressException("앞 답변이 아직 끝나지 않았습니다")
}
