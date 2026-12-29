package foundry.application.text

import foundry.domainlayer.connection.domain.model.UsePurpose
import java.time.Duration
import java.util.UUID

enum class TextProvider { FAKE, CHATGPT }

enum class TextRole { USER, ASSISTANT }

class TextMessage(val role: TextRole, val text: String)

/** 모델이 부를 수 있는 함수. [parameters] 는 이름과 설명이고 모두 필수인 문자열이다. */
class ToolSpec(val name: String, val description: String, val parameters: Map<String, String>)

/** 모델이 만든 값이라 [name] 과 [arguments] 는 선언과 다를 수 있다. */
class ToolCall(val id: String, val name: String, val arguments: Map<String, String>)

/** [output] 은 JSON 으로 쓸 수 있는 값만 담는다. */
class ToolResult(val callId: String, val output: Map<String, Any?>)

/** 다음 요청에 그대로 돌려줄 공급사 전용 값. 만든 어댑터만 안을 본다. */
interface TextCarry

/** 도구를 부른 응답 하나와 그 결과. */
class ToolTurn(val carry: TextCarry?, val results: List<ToolResult>)

/**
 * [requestedBy] 와 [purpose] 는 구독을 써도 되는 요청인지 정한다. 어댑터가 추측하지 않게 기본값을 두지 않는다.
 * [turns] 는 이 답변에서 이미 끝난 도구 왕복이다.
 */
class TextRequest(
    val requestedBy: UUID,
    val purpose: UsePurpose,
    val instructions: String,
    val messages: List<TextMessage>,
    val tools: List<ToolSpec> = emptyList(),
    val turns: List<ToolTurn> = emptyList(),
)

/**
 * 글을 바로 흘려 받는 공급사. 접수와 조회가 나뉜 작업용 [foundry.application.provider.ProviderPort] 와 따로 둔다(ADR-045).
 * 시간 제한은 부르는 쪽이 정하고 [TextStream.close] 로 끊는다. 부르기 전과 [TextEvent.NextRound] 마다
 * [TextLimitStore.remainingPause] 를 보고, [TextEvent.Failed.limit] 를 받으면 [TextLimitStore.pause] 로 남긴다.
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
    /** [wait] 안에 사건이 없으면 null. 끝 사건(Completed, ToolCalls, Failed, Lost)은 한 번만 나오고 그 뒤는 null 이다. */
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

    /** 도구의 시작이나 끝. 공급사가 아니라 [ToolLoop] 가 낸다. */
    class Tool(val notice: ToolNotice) : TextEvent

    /**
     * 도구가 끝나 결과를 붙인 요청을 보낼 수 있다. [ToolLoop] 가 낸다.
     * 답변을 이어 가도 되는지 확인한 뒤 [TextStream.next] 를 부르는 스레드에서 [start] 를 한 번 부른다. 그 전에는 나가지 않는다.
     */
    class NextRound(val start: () -> Unit) : TextEvent

    data object Completed : TextEvent

    /** 응답은 온전히 끝났고 도구의 결과를 기다린다. 결과를 붙인 새 요청으로 이어 간다. */
    class ToolCalls(val calls: List<ToolCall>, val carry: TextCarry?) : TextEvent

    /** 보내지 않았거나 공급사가 거절이나 오류로 답했다. 결과를 안다. */
    class Failed(val reason: TextFailure, val limit: TextLimit? = null) : TextEvent

    /** 보낸 뒤 완료 신호 없이 끊겼다. 결과를 모른다. */
    data object Lost : TextEvent
}

enum class ToolState { STARTED, DONE, FAILED }

/** 사용자에게 보일 도구의 진행. [target] 은 검색어나 주소이고 모델이 만든 글이다. [count] 는 찾은 결과의 수다. */
class ToolNotice(
    val tool: String,
    val state: ToolState,
    val target: String,
    val reason: String? = null,
    val count: Int? = null,
)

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

    /** 도구만 계속 불러 답을 끝내지 못했다. 공급사가 아니라 [ToolLoop] 가 낸다. */
    TOOL_LIMIT,
}
