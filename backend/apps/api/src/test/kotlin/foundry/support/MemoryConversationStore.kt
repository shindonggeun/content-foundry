package foundry.support

import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.application.service.AnswerClient
import foundry.domainlayer.conversation.domain.model.Answer
import foundry.domainlayer.conversation.domain.model.AnswerReason
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.conversation.domain.model.ConversationPosition
import foundry.domainlayer.conversation.domain.model.ImportedFrom
import foundry.domainlayer.conversation.domain.model.KeepAlive
import foundry.domainlayer.conversation.domain.model.Message
import foundry.domainlayer.conversation.domain.model.Question
import foundry.domainlayer.conversation.domain.model.Turn
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRole
import foundry.domainlayer.text.domain.model.ToolNotice
import java.io.IOException
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** 메모리에 둔 대화. 트랜잭션은 없다. SQL 과 제약은 PostgreSQL 테스트가 본다. */
class MemoryConversationStore : ConversationStore {
    private val conversations = mutableMapOf<UUID, Conversation>()
    private val messages = mutableListOf<Message>()

    /** 메시지 ID 별 대화 ID. */
    private val owners = mutableMapOf<UUID, UUID>()

    /** 생존 표시와 함께 저장한 글. null 은 글이 그대로였다는 뜻이다. */
    val kept: MutableList<String?> = Collections.synchronizedList(mutableListOf())

    /** [keepAlive] 의 결과. 던지면 DB 장애다. */
    var onKeepAlive: () -> KeepAlive = { KeepAlive.KEPT }

    /** [finish] 하기 전에 부른다. 던지면 DB 장애다. */
    var beforeFinish: () -> Unit = {}

    /** 마지막으로 만든 답변. */
    val lastAnswer: Message get() = synchronized(this) { messages.last { it.answer != null } }

    @Synchronized
    fun add(createdBy: UUID = UUID.randomUUID()): Conversation =
        Conversation(UUID.randomUUID(), UUID.randomUUID(), null, null, createdBy, 0, Instant.EPOCH, null)
            .also { conversations[it.id] = it }

    @Synchronized
    fun messagesOf(conversationId: UUID): List<Message> = messages.filter { owners[it.id] == conversationId }

    @Synchronized
    override fun findByMember(conversationId: UUID, userId: UUID) = conversations[conversationId]

    override fun expireStale(conversationId: UUID) = Unit

    override fun interrupt(conversationId: UUID, answerId: UUID?) = unused()

    override fun lock(conversationId: UUID): Conversation {
        val found = checkNotNull(findByMember(conversationId, UUID.randomUUID()))
        val count = messagesOf(conversationId).size
        return Conversation(found.id, found.channelId, null, null, found.createdBy, count, found.createdAt, null)
    }

    override fun findMessages(conversationId: UUID, before: Int?, limit: Int, maxChars: Int) =
        messagesOf(conversationId).reversed().take(limit)

    override fun findTurn(conversationId: UUID, answerId: UUID): Turn {
        val (question, answer) = messagesOf(conversationId).zipWithNext().single { (_, answer) -> answer.id == answerId }
        return Turn(question, answer)
    }

    override fun hasStreamingAnswer(conversationId: UUID) =
        messagesOf(conversationId).any { it.answer?.state == AnswerState.STREAMING }

    @Synchronized
    override fun appendTurn(
        conversation: Conversation,
        question: Question,
        provider: TextProvider,
        model: String,
        omittedMessages: Int,
    ): Turn {
        val streaming = Answer(AnswerState.STREAMING, null, provider, model, omittedMessages, stopRequested = false, null)
        val seq = messagesOf(conversation.id).size + 1
        val asked =
            Message(UUID.randomUUID(), seq, TextRole.USER, question.text, Instant.EPOCH, answer = null, question.template)
        val answer = Message(UUID.randomUUID(), seq + 1, TextRole.ASSISTANT, "", Instant.EPOCH, streaming)
        listOf(asked, answer).forEach {
            messages += it
            owners[it.id] = conversation.id
        }
        return Turn(asked, answer)
    }

    override fun keepAlive(answerId: UUID, text: String?): KeepAlive {
        val result = onKeepAlive()
        kept += text
        return result
    }

    override fun finish(answerId: UUID, state: AnswerState, reason: AnswerReason?, text: String): Message? {
        beforeFinish()
        return synchronized(this) {
            val index = messages.indexOfFirst { it.id == answerId && it.answer?.state == AnswerState.STREAMING }
            if (index < 0) return@synchronized null
            // `conversation_messages_answer` 의 규칙
            check((state == AnswerState.INTERRUPTED || state == AnswerState.FAILED) == (reason != null))
            check(state != AnswerState.COMPLETED || text.isNotBlank())
            check(state != AnswerState.FAILED || text.isEmpty())
            val old = messages[index]
            val started = checkNotNull(old.answer)
            val ended = Answer(
                state, reason, started.provider, started.model, started.omittedMessages,
                stopRequested = state == AnswerState.STOPPED, finishedAt = Instant.EPOCH,
            )
            Message(old.id, old.seq, old.role, text, old.createdAt, ended).also { messages[index] = it }
        }
    }

    override fun insert(id: UUID, channelId: UUID, contentId: UUID?, title: String?, createdBy: UUID) = unused()

    override fun rename(conversationId: UUID, title: String) = unused()

    override fun setArchived(conversationId: UUID, archived: Boolean) = unused()

    override fun findByChannel(
        channelId: UUID,
        contentId: UUID?,
        after: ConversationPosition?,
        limit: Int,
        archived: Boolean,
        q: String?,
    ) = unused()

    override fun findMessage(conversationId: UUID, messageId: UUID) = unused()

    override fun appendImportedTurn(conversation: Conversation, text: String, title: String, answer: String, importedFrom: ImportedFrom) = unused()

    override fun requestStop(conversationId: UUID, messageId: UUID) = unused()

    private fun unused(): Nothing = error("이 테스트는 쓰지 않는다")
}

/** 받은 사건을 글로 적는다. */
class RecordingAnswerClient : AnswerClient {
    val events = CopyOnWriteArrayList<String>()

    /** 이 사건부터 연결이 끊긴다. */
    var disconnectAt: String? = null

    /** 쓰기가 끝날 때마다 부른다. */
    var onWrite: () -> Unit = {}

    override fun accepted(turn: Turn) = write("accepted ${turn.answer.answer?.state}")

    override fun delta(text: String) = write("delta $text")

    override fun tool(notice: ToolNotice) = write("tool ${notice.tool} ${notice.state}")

    override fun finished(answer: Message) = write("finished ${answer.answer?.state}")

    override fun heartbeat() = write("heartbeat")

    private fun write(event: String) {
        if (disconnectAt?.let(event::startsWith) == true) throw IOException("Broken pipe")
        events += event
        onWrite()
    }
}
