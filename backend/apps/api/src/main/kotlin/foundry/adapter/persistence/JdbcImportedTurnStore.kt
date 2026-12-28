package foundry.adapter.persistence

import foundry.application.conversation.Conversation
import foundry.application.conversation.ImportedFrom
import foundry.application.conversation.ImportedTurnStore
import foundry.application.kinds
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `conversations`, `conversation_messages` 에 사람이 가져온 쌍을 넣는다. 읽는 것은 [JdbcConversationStore] 다. */
@Repository
class JdbcImportedTurnStore(private val jdbc: JdbcClient) : ImportedTurnStore {
    override fun append(
        conversation: Conversation,
        question: String,
        title: String,
        answer: String,
        importedFrom: ImportedFrom,
    ): UUID {
        val answerId = UUID.randomUUID()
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
        // 공급사, 모델, 보내지 않은 메시지 수는 모르므로 적지 않는다
        val insert = jdbc
            .sql(
                """
                INSERT INTO conversation_messages
                    (id, channel_id, conversation_id, seq, role, body, state, finished_at, imported_from)
                VALUES
                    (:questionId, :channelId, :conversationId, :questionSeq, 'USER', :question, NULL, NULL, NULL),
                    (:answerId, :channelId, :conversationId, :answerSeq, 'ASSISTANT', :answer,
                     'COMPLETED', now(), :importedFrom)
                """,
            )
            .param("questionId", UUID.randomUUID())
            .param("answerId", answerId)
            .param("channelId", conversation.channelId)
            .param("conversationId", conversation.id)
            .param("questionSeq", conversation.messageCount + 1)
            .param("answerSeq", conversation.messageCount + 2)
            .param("question", question)
            .param("answer", answer)
            .param("importedFrom", importedFrom.name)
        try {
            count.update()
            insert.update()
        } catch (e: DataIntegrityViolationException) {
            // PostgreSQL 은 거절한 행을 오류 문장에 적는다. 가져온 글이 로그에 남지 않게 원인을 붙이지 않는다
            throw IllegalStateException("가져온 답변을 저장하지 못했습니다(${e.kinds()})")
        }
        return answerId
    }
}
