package foundry.domainlayer.text.domain.model

sealed interface TextEvent {
    /** 받은 그대로라 NUL 이나 짝 없는 surrogate 가 있을 수 있다. */
    class Delta(val text: String) : TextEvent

    /** 글은 없지만 공급사가 살아 있다. 첫 글자까지 오래 생각하는 모델이 있다. */
    data object Progress : TextEvent

    /** 도구의 시작이나 끝. 공급사가 아니라 `ToolLoop` 가 낸다. */
    class Tool(val notice: ToolNotice) : TextEvent

    /**
     * 도구가 끝나 결과를 붙인 요청을 보낼 수 있다. `ToolLoop` 가 낸다.
     * 답변을 이어 가도 되는지 확인한 뒤 `TextStream.next` 를 부르는 스레드에서 [start] 를 한 번 부른다. 그 전에는 나가지 않는다.
     */
    class NextRound(val start: () -> Unit) : TextEvent

    /** 한 응답에서 받은 검색을 원문 읽기 전에 함께 기록한다. */
    class WebSearch(val calls: Int, val citations: List<Citation>, val rejected: Boolean = false) : TextEvent

    data object Completed : TextEvent

    /** 응답은 온전히 끝났고 도구의 결과를 기다린다. 결과를 붙인 새 요청으로 이어 간다. */
    class ToolCalls(val calls: List<ToolCall>, val carry: TextCarry?) : TextEvent

    /** 보내지 않았거나 공급사가 거절이나 오류로 답했다. 결과를 안다. */
    class Failed(val reason: TextFailure, val limit: TextLimit? = null) : TextEvent

    /** 보낸 뒤 완료 신호 없이 끊겼다. 결과를 모른다. */
    data object Lost : TextEvent
}

class Citation(val url: String, val title: String)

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

    /** 도구만 계속 불러 답을 끝내지 못했다. 공급사가 아니라 `ToolLoop` 가 낸다. */
    TOOL_LIMIT,
}
