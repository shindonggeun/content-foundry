package foundry.application.search

import java.time.Instant

/** 도구가 결과를 주지 못한 이유. */
enum class ToolFailure {
    INVALID_ARGUMENT,
    LIMIT_EXCEEDED,
    UNKNOWN_TOOL,

    /** 서버 안의 오류. 기록을 저장하지 못한 것도 포함한다. */
    TOOL_ERROR,

    /** 검색 서버에 닿지 못했거나 응답을 읽을 수 없다. */
    SEARCH_UNAVAILABLE,

    /** 검색 서버가 요청을 거절했다. 403 이면 JSON 형식이 꺼져 있다. */
    SEARCH_REJECTED,

    /** 쓸 수 있는 결과가 없고 답하지 않은 엔진이 있다. 모든 엔진이 답했는데 결과가 없는 것과 다르다. */
    ENGINES_FAILED,

    /** 사용자가 적은 주소도, 이 대화의 검색 결과도 아니다. */
    URL_NOT_ALLOWED,

    /** 내부 주소로 풀리거나, 읽지 않는 주소(https 에서 http, 다른 포트, 한글 도메인 등)로 옮겨 갔다. */
    BLOCKED_ADDRESS,
    UNREACHABLE,
    TIMEOUT,
    TOO_MANY_REDIRECTS,
    HTTP_STATUS,
    UNSUPPORTED_TYPE,
    TOO_LARGE,

    /** 응답은 받았지만 본문에 글이 없다. */
    NO_TEXT,
}

enum class SearchProvider { FAKE, SEARXNG }

enum class PageProvider { FAKE, HTTP }

/**
 * 검색 서버. 실패도 [SearchOutcome] 으로 돌려준다. 예외는 DB 트랜잭션 안에서 부를 때만 던진다.
 * 부르는 스레드가 interrupt 되면 그 표시를 남긴 채 바로 실패로 돌아온다.
 */
interface SearchPort {
    val provider: SearchProvider

    fun search(query: SearchQuery): SearchOutcome
}

/** 원문 읽기. 실패, 예외, interrupt 의 규칙은 [SearchPort] 와 같다. 내부망에 접속하지 않는 것은 구현이 지킨다. */
interface PagePort {
    val provider: PageProvider

    fun read(url: WebUrl): PageOutcome
}

/** [unresponsive] 는 답하지 않은 검색 엔진이다. 일부만 답해도 결과는 온다. */
sealed interface SearchOutcome {
    val unresponsive: List<UnresponsiveEngine>

    /** [results] 는 [MAX_RESULTS] 개까지이고 비어 있을 수 있다. */
    class Found(
        val results: List<SearchResult>,
        override val unresponsive: List<UnresponsiveEngine> = emptyList(),
    ) : SearchOutcome

    class Failed(
        val reason: ToolFailure,
        val httpStatus: Int? = null,
        override val unresponsive: List<UnresponsiveEngine> = emptyList(),
    ) : SearchOutcome

    companion object {
        const val MAX_RESULTS = 8
    }
}

/** 검색 엔진이 보여 준 것이고 원문이 아니다. [title] 과 [snippet] 은 비어 있을 수 있다. */
class SearchResult(val url: WebUrl, title: String, snippet: String, engine: String?) {
    val title = oneLine(title, 200)
    val snippet = oneLine(snippet, 300)
    val engine = engine?.let { oneLine(it, 64) }?.ifEmpty { null }
}

/** [message] 는 검색 서버의 언어 설정에 따라 달라 분류하지 않는다. */
class UnresponsiveEngine(engine: String, message: String) {
    val engine = oneLine(engine, 64)
    val message = oneLine(message, 120)
}

sealed interface PageOutcome {
    class Read(val page: WebPage) : PageOutcome

    /** [httpStatus] 는 [ToolFailure.HTTP_STATUS] 에만 있다. */
    class Failed(val reason: ToolFailure, val httpStatus: Int? = null) : PageOutcome
}

/** 읽은 문서. [text] 는 비어 있지 않고, [MAX_CHARS] 를 넘어 뒤를 버렸으면 [truncated] 다. */
class WebPage(
    val finalUrl: WebUrl,
    val mediaType: String,
    val title: String?,
    val publishedAt: Instant?,
    val text: String,
    val truncated: Boolean,
) {
    companion object {
        /** `web_page_versions.body` 와 같다. */
        const val MAX_CHARS = 100_000
    }
}
