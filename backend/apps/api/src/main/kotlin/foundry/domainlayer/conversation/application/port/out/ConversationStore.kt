package foundry.domainlayer.conversation.application.port.out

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
import java.util.UUID

interface ConversationStore {
    /** [contentId] 가 이 채널의 콘텐츠가 아니면 null. */
    fun insert(id: UUID, channelId: UUID, contentId: UUID?, title: String?, createdBy: UUID): Conversation?

    /** 대화가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(conversationId: UUID, userId: UUID): Conversation?

    /** 보관 여부와 제목, 선택한 콘텐츠로 거른 뒤 [after] 다음부터 [limit] 개까지 읽는다. */
    fun findByChannel(
        channelId: UUID,
        contentId: UUID?,
        after: ConversationPosition?,
        limit: Int,
        archived: Boolean = false,
        q: String? = null,
    ): List<Conversation>

    fun rename(conversationId: UUID, title: String): Conversation

    fun setArchived(conversationId: UUID, archived: Boolean)

    /** 트랜잭션이 끝날 때까지 대화를 잠그고 읽는다. */
    fun lock(conversationId: UUID): Conversation

    /**
     * 최근 것부터 [limit] 개까지. [before] 가 있으면 그 `seq` 보다 앞의 메시지만 읽는다.
     * 앞서 고른 글의 합이 [maxChars] 자에 닿으면 더 고르지 않는다. 적어도 한 건은 돌려준다.
     */
    fun findMessages(conversationId: UUID, before: Int?, limit: Int, maxChars: Int = Int.MAX_VALUE): List<Message>

    fun findMessage(conversationId: UUID, messageId: UUID): Message?

    /** [answerId] 의 답변과 그 질문. */
    fun findTurn(conversationId: UUID, answerId: UUID): Turn

    fun hasStreamingAnswer(conversationId: UUID): Boolean

    /** 질문과 빈 STREAMING 답변을 이어 붙인다. [lock] 으로 읽은 [conversation] 만 받는다. */
    fun appendTurn(
        conversation: Conversation,
        question: Question,
        provider: TextProvider,
        model: String,
        omittedMessages: Int,
    ): Turn

    /** 질문과 가져온 답변을 이어 붙인다. [lock] 으로 읽은 [conversation] 만 받는다. [title] 은 [appendTurn] 과 같다. */
    fun appendImportedTurn(
        conversation: Conversation,
        text: String,
        title: String,
        answer: String,
        importedFrom: ImportedFrom,
    ): Turn

    /** 진행 중인 답변에 중지를 표시한다. 끝내는 것은 스트리밍하는 쪽이 한다. */
    fun requestStop(conversationId: UUID, messageId: UUID)

    /** 받은 글을 저장하고 생존 표시를 120초 뒤로 미룬다. [text] 가 null 이면 글은 그대로 둔다. 트랜잭션 밖에서 부른다. */
    fun keepAlive(answerId: UUID, text: String?): KeepAlive

    /** 진행 중인 답변을 끝내고 돌려준다. 이미 끝났으면 바꾸지 않고 null. 트랜잭션 밖에서 부른다. */
    fun finish(answerId: UUID, state: AnswerState, reason: AnswerReason?, text: String): Message?

    /**
     * 받는 중인 [answerId] 와 생존 표시가 만료된 답변을 서버 중단으로 끝낸다. 이미 끝난 답변은 그대로다. 만료를 기다리지 않으므로
     * [answerId] 를 받던 쪽이 멈췄거나 더 저장할 수 없을 때만 넣는다. 새 질문을 넣는 트랜잭션에서 [lock] 다음에 부른다.
     * 답변보다 채널을 먼저 잠근다.
     */
    fun interrupt(conversationId: UUID, answerId: UUID?)

    /** 생존 표시가 만료된 답변을 서버 중단으로 끝낸다. 부르는 쪽의 롤백에 묻히지 않게 트랜잭션 밖에서 부른다. */
    fun expireStale(conversationId: UUID)
}
