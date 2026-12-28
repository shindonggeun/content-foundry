package foundry.application.text

import foundry.application.connection.UsePurpose
import java.time.Duration
import java.util.UUID

enum class TextProvider { FAKE, CHATGPT }

enum class TextRole { USER, ASSISTANT }

class TextMessage(val role: TextRole, val text: String)

/** [requestedBy] 와 [purpose] 는 구독을 써도 되는 요청인지 정한다. 어댑터가 추측하지 않게 기본값을 두지 않는다. */
class TextRequest(
    val requestedBy: UUID,
    val purpose: UsePurpose,
    val instructions: String,
    val messages: List<TextMessage>,
)

/**
 * 글을 바로 흘려 받는 공급사. 접수와 조회가 나뉜 작업용 [foundry.application.provider.ProviderPort] 와 따로 둔다(ADR-045).
 * 시간 제한은 부르는 쪽이 정하고 [TextStream.close] 로 끊는다. 부르기 전에 [TextLimitStore.remainingPause] 를 보고,
 * [TextEvent.Failed.limit] 를 받으면 [TextLimitStore.pause] 로 남긴다.
 */
interface TextPort {
    val provider: TextProvider
    val model: String

    /**
     * 바로 돌아온다. 한 번 부르면 공급사 요청은 많아야 한 번 나가고, 실패는 [TextStream.next] 로 알린다.
     * DB 트랜잭션 안에서 부르면 예외를 던진다. 답을 받는 동안 연결을 잡고, 롤백하면 부른 기록이 사라진다.
     */
    fun start(request: TextRequest): TextStream
}

interface TextStream : AutoCloseable {
    /** [wait] 안에 사건이 없으면 null. 끝 사건(Completed, Failed, Lost)은 한 번만 나오고 그 뒤는 null 이다. */
    fun next(wait: Duration): TextEvent?

    /**
     * 여러 번 불러도 된다. 아직 보내지 않았으면 보내지 않고, 보냈으면 그 요청만 취소한다.
     * 토큰을 갱신하는 스레드를 interrupt 하지 않는다. 갱신 중에 끊으면 refresh token 을 잃는다.
     */
    override fun close()
}

sealed interface TextEvent {
    /** 받은 그대로라 NUL 이나 짝 없는 surrogate 가 있을 수 있다. */
    class Delta(val text: String) : TextEvent

    /** 글은 없지만 공급사가 살아 있다. 첫 글자까지 오래 생각하는 모델이 있다. */
    data object Progress : TextEvent

    data object Completed : TextEvent

    /** 보내지 않았거나 공급사가 거절이나 오류로 답했다. 결과를 안다. */
    class Failed(val reason: TextFailure, val limit: TextLimit? = null) : TextEvent

    /** 보낸 뒤 완료 신호 없이 끊겼다. 결과를 모른다. */
    data object Lost : TextEvent
}

enum class TextFailure {
    NOT_CONNECTED,

    /** 공급사가 토큰을 거절한 것도 포함한다. */
    RELOGIN_REQUIRED,
    NOT_OWNER,
    OWNER_INACTIVE,
    CONSENT_REQUIRED,

    /** 토큰을 지금 얻지 못했다. 요청은 보내지 않았다. */
    TOKEN_UNAVAILABLE,

    /** 이 계정은 구독을 이렇게 쓸 수 없다. */
    NOT_ELIGIBLE,
    LIMIT_REACHED,
    REJECTED,
    PROVIDER_ERROR,

    /** 모델이 답하기를 거절했다. */
    REFUSED,

    /** 공급사가 답을 다 만들지 못했다고 알렸다. */
    INCOMPLETE,
    TOO_LONG,
}
