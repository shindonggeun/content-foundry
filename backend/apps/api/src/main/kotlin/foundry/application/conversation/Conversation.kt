package foundry.application.conversation

import foundry.domainlayer.prompt.domain.model.PromptInput
import foundry.domainlayer.prompt.domain.model.TemplateRef
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRole
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** [messageCount] 는 마지막 메시지의 `seq` 와 같다. */
class Conversation(
    val id: UUID,
    val channelId: UUID,
    val contentId: UUID?,
    val title: String?,
    val createdBy: UUID,
    val messageCount: Int,
    val createdAt: Instant,
    val lastMessageAt: Instant?,
)

/** [answer] 는 [TextRole.ASSISTANT] 에만 있다. [template] 은 템플릿으로 보낸 질문에만 있고, [text] 는 변수를 채운 글이다. */
class Message(
    val id: UUID,
    val seq: Int,
    val role: TextRole,
    val text: String,
    val createdAt: Instant,
    val answer: Answer?,
    val template: TemplateRef? = null,
)

/** 보낼 메시지. 직접 쓴 글이거나 서버가 채울 템플릿이다. */
sealed interface MessageInput {
    class Text(val text: String) : MessageInput

    class Template(val prompt: PromptInput) : MessageInput
}

/** 저장할 질문. [title] 은 대화에 제목이 없을 때만 쓴다. */
class Question(val text: String, val title: String, val template: TemplateRef?)

/** [omittedMessages] 는 공급사에 보내지 않은 앞 메시지 수다. 길이를 넘었거나 답변 글이 없는 턴이다. */
class Answer(
    val state: AnswerState,
    val reason: AnswerReason?,
    val provider: TextProvider?,
    val model: String?,
    val omittedMessages: Int?,
    val stopRequested: Boolean,
    val finishedAt: Instant?,
    /** 사람이 다른 서비스에서 가져온 답변에만 있다. 이때 [provider], [model], [omittedMessages] 는 모르는 값이라 null 이다. */
    val importedFrom: ImportedFrom? = null,
)

/** 가져온 답변을 만든 서비스. 사용자가 고른 값이고 확인하지 않는다. */
enum class ImportedFrom { CHATGPT, GEMINI, OTHER }

/** 끝난 상태는 다시 바뀌지 않는다. */
enum class AnswerState {
    STREAMING,
    COMPLETED,

    /** 사용자가 중지했다. */
    STOPPED,

    /** 도중에 끊겼거나 결과를 모른다. 받은 글이 있으면 남는다. */
    INTERRUPTED,

    /** 글을 받지 못하고 끝났다. */
    FAILED,
}

/** 앞쪽은 [TextFailure] 와 이름이 같다. */
enum class AnswerReason {
    NOT_CONNECTED,
    RELOGIN_REQUIRED,
    NOT_OWNER,
    OWNER_INACTIVE,
    CONSENT_REQUIRED,
    TOKEN_UNAVAILABLE,
    NOT_ELIGIBLE,
    LIMIT_REACHED,
    REJECTED,
    PROVIDER_ERROR,
    REFUSED,
    INCOMPLETE,
    TOO_LONG,
    TOOL_LIMIT,

    /** 공급사에 보내기 전에 클라이언트가 끊겼다. */
    NOT_SENT,
    CLIENT_DISCONNECTED,

    /** 완료 신호 없이 끊겼거나 제한 시간을 넘었다. 공급사가 어디까지 처리했는지 모른다. */
    RESPONSE_LOST,
    SERVER_STOPPED,
    ;

    companion object {
        fun of(failure: TextFailure) = valueOf(failure.name)
    }
}

/** 질문과 답변. 항상 함께 저장하고 `seq` 가 이어진다. */
class Turn(val question: Message, val answer: Message)

/** 목록에서의 자리. 최근에 만든 것이 앞이고, 같은 시각은 ID 로 가른다. */
class ConversationPosition(val createdAt: Instant, val id: UUID)

/** 앞 답변이 끝나지 않았거나, 서버가 만들거나 가져오는 답변이 많다. [message] 를 그대로 응답에 적는다. */
class AnswerInProgressException(override val message: String) : RuntimeException(message)

/** 공급사가 한도에 닿아 [retryAfter] 동안 새 요청을 보내지 않는다. */
class ProviderPausedException(val retryAfter: Duration) : RuntimeException("공급사 한도에 닿아 멈췄습니다")

/** [ConversationStore.keepAlive] 의 결과. */
enum class KeepAlive {
    KEPT,
    STOP_REQUESTED,

    /** 답변이 이미 끝났거나 이 글을 저장할 수 없다. 더 받아도 남길 곳이 없다. */
    ENDED,
}

interface ConversationStore {
    /** [contentId] 가 이 채널의 콘텐츠가 아니면 null. */
    fun insert(id: UUID, channelId: UUID, contentId: UUID?, title: String?, createdBy: UUID): Conversation?

    /** 대화가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(conversationId: UUID, userId: UUID): Conversation?

    /** 채널의 대화를 [after] 다음부터 [limit] 개까지. [contentId] 가 null 이면 모든 대화다. */
    fun findByChannel(channelId: UUID, contentId: UUID?, after: ConversationPosition?, limit: Int): List<Conversation>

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

    /** 생존 표시가 만료된 답변을 서버 중단으로 끝낸다. 부르는 쪽의 롤백에 묻히지 않게 트랜잭션 밖에서 부른다. */
    fun expireStale(conversationId: UUID)
}
