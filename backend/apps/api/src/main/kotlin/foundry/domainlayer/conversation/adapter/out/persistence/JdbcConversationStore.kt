package foundry.domainlayer.conversation.adapter.out.persistence

import foundry.domainlayer.conversation.application.port.out.ConversationStore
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
import foundry.domainlayer.prompt.domain.model.TemplateRef
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRole
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import foundry.global.persistence.withoutRefusedRow
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val CONVERSATION_COLUMNS =
    "c.id, c.channel_id, c.content_id, c.title, c.created_by, c.message_count, c.created_at, c.last_message_at, c.archived_at"

private const val MESSAGE_COLUMNS =
    "id, seq, role, body, created_at, state, reason, provider, model, omitted_messages, stop_requested_at, finished_at, " +
        "template_id, template_version, imported_from"

/** 한 바퀴가 느린 클라이언트에 쓰는 60초와 DB 대기 40초까지 막힐 수 있어 그보다 길다(ADR-045). */
private const val NEXT_ALIVE_UNTIL = "clock_timestamp() + INTERVAL '120 seconds'"

/** 받던 서버가 없어진 답변을 끝낸다. */
private const val ABANDONED =
    "state = 'INTERRUPTED', reason = 'SERVER_STOPPED', alive_until = NULL, finished_at = clock_timestamp()"

/** 모든 대화보다 앞. PostgreSQL 은 UUID 를 부호 없이 비교하므로 모든 비트가 1 인 값이 가장 크다. */
private val START = ConversationPosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))

/** `conversations`, `conversation_messages` */
@Repository
class JdbcConversationStore(private val jdbc: JdbcClient) : ConversationStore {
    override fun insert(
        id: UUID,
        channelId: UUID,
        contentId: UUID?,
        title: String?,
        createdBy: UUID,
    ): Conversation? = jdbc
        .sql(
            """
            INSERT INTO conversations AS c (id, channel_id, content_id, title, created_by)
            SELECT :id, :channelId, CAST(:contentId AS uuid), CAST(:title AS varchar), :createdBy
            WHERE CAST(:contentId AS uuid) IS NULL
               OR EXISTS (SELECT 1 FROM contents WHERE id = :contentId AND channel_id = :channelId)
            RETURNING $CONVERSATION_COLUMNS
            """,
        )
        .param("id", id)
        .param("channelId", channelId)
        .param("contentId", contentId)
        .param("title", title)
        .param("createdBy", createdBy)
        .query { rs, _ -> rs.toConversation() }
        .optional().getOrNull()

    override fun findByMember(conversationId: UUID, userId: UUID): Conversation? = jdbc
        .sql(
            """
            SELECT $CONVERSATION_COLUMNS FROM conversations c
            JOIN channel_members m ON m.channel_id = c.channel_id AND m.user_id = :userId
            WHERE c.id = :conversationId
            """,
        )
        .param("conversationId", conversationId)
        .param("userId", userId)
        .query { rs, _ -> rs.toConversation() }
        .optional().getOrNull()

    override fun findByChannel(
        channelId: UUID,
        contentId: UUID?,
        after: ConversationPosition?,
        limit: Int,
        archived: Boolean,
        q: String?,
    ): List<Conversation> = jdbc
        .sql(
            """
            SELECT $CONVERSATION_COLUMNS FROM conversations c
            WHERE c.channel_id = :channelId
              ${if (contentId == null) "" else "AND c.content_id = :contentId"}
              AND (c.archived_at IS NOT NULL) = :archived
              AND (CAST(:q AS text) IS NULL OR strpos(lower(c.title), lower(:q)) > 0)
              AND (c.created_at, c.id) < (:afterCreatedAt, :afterId)
            ORDER BY c.created_at DESC, c.id DESC
            LIMIT :limit
            """,
        )
        .param("channelId", channelId)
        .param("contentId", contentId)
        .param("archived", archived)
        .param("q", q)
        .param("afterCreatedAt", (after ?: START).createdAt.atOffset(ZoneOffset.UTC))
        .param("afterId", (after ?: START).id)
        .param("limit", limit)
        .query { rs, _ -> rs.toConversation() }
        .list()

    override fun rename(conversationId: UUID, title: String): Conversation = jdbc
        .sql("UPDATE conversations AS c SET title = :title WHERE c.id = :id RETURNING $CONVERSATION_COLUMNS")
        .param("title", title)
        .param("id", conversationId)
        .query { rs, _ -> rs.toConversation() }
        .single()

    override fun setArchived(conversationId: UUID, archived: Boolean) {
        jdbc.sql("UPDATE conversations SET archived_at = CASE WHEN :archived THEN clock_timestamp() END WHERE id = :id")
            .param("archived", archived)
            .param("id", conversationId)
            .update()
    }

    /** 이 대화를 FK 로 가리키는 행의 INSERT 는 막지 않는다. */
    override fun lock(conversationId: UUID): Conversation = jdbc
        .sql("SELECT $CONVERSATION_COLUMNS FROM conversations c WHERE c.id = :conversationId FOR NO KEY UPDATE")
        .param("conversationId", conversationId)
        .query { rs, _ -> rs.toConversation() }
        .single()

    override fun findMessages(conversationId: UUID, before: Int?, limit: Int, maxChars: Int): List<Message> = jdbc
        .sql(
            """
            SELECT $MESSAGE_COLUMNS FROM (
                SELECT *, COALESCE(sum(char_length(body)) OVER (
                    ORDER BY seq DESC ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS newer_chars
                FROM conversation_messages
                WHERE conversation_id = :conversationId AND seq < :before
                ORDER BY seq DESC
                LIMIT :limit) recent
            WHERE newer_chars < :maxChars
            ORDER BY seq DESC
            """,
        )
        .param("conversationId", conversationId)
        .param("before", before ?: Int.MAX_VALUE)
        .param("limit", limit)
        .param("maxChars", maxChars)
        .query { rs, _ -> rs.toMessage() }
        .list()

    override fun findMessage(conversationId: UUID, messageId: UUID): Message? = jdbc
        .sql("SELECT $MESSAGE_COLUMNS FROM conversation_messages WHERE id = :id AND conversation_id = :conversationId")
        .param("id", messageId)
        .param("conversationId", conversationId)
        .query { rs, _ -> rs.toMessage() }
        .optional().getOrNull()

    override fun findTurn(conversationId: UUID, answerId: UUID): Turn = jdbc
        .sql(
            """
            SELECT $MESSAGE_COLUMNS FROM conversation_messages
            WHERE conversation_id = :conversationId
              AND seq <= (SELECT seq FROM conversation_messages WHERE id = :answerId)
            ORDER BY seq DESC
            LIMIT 2
            """,
        )
        .param("conversationId", conversationId)
        .param("answerId", answerId)
        .query { rs, _ -> rs.toMessage() }
        .list()
        .let { (answer, question) -> Turn(question, answer) }

    override fun hasStreamingAnswer(conversationId: UUID): Boolean = jdbc
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM conversation_messages WHERE conversation_id = :conversationId AND state = 'STREAMING')
            """,
        )
        .param("conversationId", conversationId)
        .query { rs, _ -> rs.getBoolean(1) }
        .single()

    override fun appendTurn(
        conversation: Conversation,
        question: Question,
        provider: TextProvider,
        model: String,
        omittedMessages: Int,
    ): Turn {
        val insert = jdbc
            .sql(
                """
                INSERT INTO conversation_messages
                    (id, channel_id, conversation_id, seq, role, body, template_id, template_version,
                     state, provider, model, omitted_messages, alive_until)
                VALUES
                    (:questionId, :channelId, :conversationId, :questionSeq, 'USER', :text, :templateId, :templateVersion,
                     NULL, NULL, NULL, NULL, NULL),
                    (:answerId, :channelId, :conversationId, :answerSeq, 'ASSISTANT', '', NULL, NULL,
                     'STREAMING', :provider, :model, :omittedMessages, $NEXT_ALIVE_UNTIL)
                RETURNING $MESSAGE_COLUMNS
                """,
            )
            .param("questionId", UUID.randomUUID())
            .param("answerId", UUID.randomUUID())
            .param("channelId", conversation.channelId)
            .param("conversationId", conversation.id)
            .param("questionSeq", conversation.messageCount + 1)
            .param("answerSeq", conversation.messageCount + 2)
            .param("text", question.text)
            .param("templateId", question.template?.templateId)
            .param("templateVersion", question.template?.version)
            .param("provider", provider.name)
            .param("model", model)
            .param("omittedMessages", omittedMessages)
        return append(conversation, question.title, insert)
    }

    override fun appendImportedTurn(
        conversation: Conversation,
        text: String,
        title: String,
        answer: String,
        importedFrom: ImportedFrom,
    ): Turn {
        // 공급사, 모델, 보내지 않은 메시지 수는 모르므로 적지 않는다
        val insert = jdbc
            .sql(
                """
                INSERT INTO conversation_messages
                    (id, channel_id, conversation_id, seq, role, body, state, finished_at, imported_from)
                VALUES
                    (:questionId, :channelId, :conversationId, :questionSeq, 'USER', :text, NULL, NULL, NULL),
                    (:answerId, :channelId, :conversationId, :answerSeq, 'ASSISTANT', :answer,
                     'COMPLETED', now(), :importedFrom)
                RETURNING $MESSAGE_COLUMNS
                """,
            )
            .param("questionId", UUID.randomUUID())
            .param("answerId", UUID.randomUUID())
            .param("channelId", conversation.channelId)
            .param("conversationId", conversation.id)
            .param("questionSeq", conversation.messageCount + 1)
            .param("answerSeq", conversation.messageCount + 2)
            .param("text", text)
            .param("answer", answer)
            .param("importedFrom", importedFrom.name)
        return append(conversation, title, insert)
    }

    /** 대화의 메시지 수와 제목을 고치고 [insert] 로 두 행을 넣는다. */
    private fun append(conversation: Conversation, title: String, insert: JdbcClient.StatementSpec): Turn {
        val count = jdbc
            .sql(
                """
                UPDATE conversations
                SET message_count = message_count + 2, last_message_at = now(), title = COALESCE(title, :title)
                WHERE id = :id
                """,
            )
            .param("title", title)
            .param("id", conversation.id)
        val (question, answer) = withoutRefusedRow {
            count.update()
            insert.query { rs, _ -> rs.toMessage() }.list().sortedBy { it.seq }
        }
        return Turn(question, answer)
    }

    override fun requestStop(conversationId: UUID, messageId: UUID) {
        jdbc.sql(
            """
            UPDATE conversation_messages SET stop_requested_at = COALESCE(stop_requested_at, clock_timestamp())
            WHERE id = :id AND conversation_id = :conversationId AND state = 'STREAMING'
            """,
        )
            .param("id", messageId)
            .param("conversationId", conversationId)
            .update()
    }

    @Transactional(propagation = Propagation.NEVER)
    override fun keepAlive(answerId: UUID, text: String?): KeepAlive {
        val statement = jdbc
            .sql(
                """
                UPDATE conversation_messages SET body = COALESCE(CAST(:body AS text), body), alive_until = $NEXT_ALIVE_UNTIL
                WHERE id = :id AND state = 'STREAMING'
                RETURNING stop_requested_at IS NOT NULL AS stop_requested
                """,
            )
            .param("id", answerId)
            .param("body", text)
        val stopRequested = try {
            statement.query { rs, _ -> rs.getBoolean("stop_requested") }.optional().getOrNull()
        } catch (_: DataIntegrityViolationException) {
            null
        }
        return when (stopRequested) {
            null -> KeepAlive.ENDED
            true -> KeepAlive.STOP_REQUESTED
            false -> KeepAlive.KEPT
        }
    }

    @Transactional(propagation = Propagation.NEVER)
    override fun finish(answerId: UUID, state: AnswerState, reason: AnswerReason?, text: String): Message? = jdbc
        .sql(
            """
            UPDATE conversation_messages
            SET state = :state, reason = :reason, body = :body, alive_until = NULL, finished_at = clock_timestamp()
            WHERE id = :id AND state = 'STREAMING'
            RETURNING $MESSAGE_COLUMNS
            """,
        )
        .param("id", answerId)
        .param("state", state.name)
        .param("reason", reason?.name)
        .param("body", text)
        .query { rs, _ -> rs.toMessage() }
        .optional().getOrNull()

    @Transactional(propagation = Propagation.MANDATORY)
    override fun interrupt(conversationId: UUID, answerId: UUID?) {
        // 뒤이어 질문을 넣으면 트리거가 채널을 FOR SHARE 로 잠근다(V24). 채널 보관은 채널을 잠근 뒤 답변을 고치므로,
        // 답변부터 잠그면 서로 기다린다
        jdbc.sql(
            """
            SELECT 1 FROM channels
            WHERE id = (SELECT channel_id FROM conversations WHERE id = :conversationId)
            FOR SHARE
            """,
        )
            .param("conversationId", conversationId)
            .query { _, _ -> }.single()
        jdbc.sql(
            """
            UPDATE conversation_messages
            SET $ABANDONED
            WHERE conversation_id = :conversationId AND state = 'STREAMING'
              AND (id = CAST(:answerId AS uuid) OR alive_until < clock_timestamp())
            """,
        )
            .param("conversationId", conversationId)
            .param("answerId", answerId)
            .update()
    }

    @Transactional(propagation = Propagation.NEVER)
    override fun expireStale(conversationId: UUID) {
        jdbc.sql(
            """
            UPDATE conversation_messages
            SET $ABANDONED
            WHERE conversation_id = :conversationId AND state = 'STREAMING' AND alive_until < clock_timestamp()
            """,
        )
            .param("conversationId", conversationId)
            .update()
    }

    private fun ResultSet.toConversation() = Conversation(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        contentId = getObject("content_id", UUID::class.java),
        title = getString("title"),
        createdBy = uuid("created_by"),
        messageCount = getInt("message_count"),
        createdAt = instant("created_at"),
        lastMessageAt = instantOrNull("last_message_at"),
        archivedAt = instantOrNull("archived_at"),
    )

    private fun ResultSet.toMessage() = Message(
        id = uuid("id"),
        seq = getInt("seq"),
        role = TextRole.valueOf(getString("role")),
        text = getString("body"),
        createdAt = instant("created_at"),
        answer = getString("state")?.let(AnswerState::valueOf)?.let { state ->
            Answer(
                state = state,
                reason = getString("reason")?.let(AnswerReason::valueOf),
                provider = getString("provider")?.let(TextProvider::valueOf),
                model = getString("model"),
                // getInt 는 NULL 을 0 으로 돌려준다
                omittedMessages = getObject("omitted_messages", Int::class.javaObjectType),
                stopRequested = instantOrNull("stop_requested_at") != null,
                finishedAt = instantOrNull("finished_at"),
                importedFrom = getString("imported_from")?.let(ImportedFrom::valueOf),
            )
        },
        template = getObject("template_id", UUID::class.java)?.let { TemplateRef(it, getInt("template_version")) },
    )
}
