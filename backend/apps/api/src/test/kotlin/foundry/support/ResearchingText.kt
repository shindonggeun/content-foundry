package foundry.support

import foundry.domainlayer.search.application.port.out.PagePort
import foundry.domainlayer.search.application.port.out.SearchPort
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.SearchResult
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.application.port.out.TextStream
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.ToolCall
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS

/** 합성 원문. 질문의 출력 예시에 있는 주소와 다르다. */
const val CABLE_URL = "https://news.example.org/cable"
const val CABLE_QUOTE = "수리선이 케이블을 끌어올려 다시 잇는다."
const val CABLE_PAGE = "해저 케이블 안내.\n$CABLE_QUOTE\n작업은 여러 날이 걸린다."

/** `contracts/research-draft.schema.json` 의 답변. 기본값은 [CABLE_PAGE] 로 확인되는 사실 하나다. */
fun researchAnswer(
    url: String = CABLE_URL, quote: String = CABLE_QUOTE, relation: String = "SUPPORTS", type: String = "FACT",
): String = Contracts.json.writeValueAsString(
    mapOf(
        "claims" to listOf(
            mapOf(
                "statement" to "끊어진 해저 케이블은 수리선이 잇는다.", "scope" to "해저 광케이블", "type" to type,
                "evidence" to listOf(mapOf("url" to url, "quote" to quote, "relation" to relation)),
            ),
        ),
    ),
)

/**
 * [web] 을 한 번 검색하고 찾은 원문을 읽은 뒤 [answer] 로 답하는 가짜 공급사. 끝 사건이 없으면 [awaitCall] 로 꺼낸 답변에
 * 이어서 낸다.
 */
class ResearchingText(val web: CableWeb = CableWeb()) : TextPort {
    override val provider = TextProvider.FAKE
    override val model = "researching-text-1"

    /** 도구를 쓴 뒤의 사건. 답변마다 부른다. */
    @Volatile
    var answer: () -> List<TextEvent> = { done(researchAnswer()) }

    /** 받은 모든 요청. 도구를 쓸 때마다 하나씩 는다. */
    val requests = CopyOnWriteArrayList<TextRequest>()

    /** 새로 보낸 질문의 수. */
    val questions: Int get() = requests.count { it.turns.isEmpty() }

    /** 도구를 쓰고 난 뒤의 답변. */
    private val streams = LinkedBlockingQueue<ScriptedStream>()

    override fun start(request: TextRequest): TextStream {
        requests += request
        return when (request.turns.size) {
            0 -> ScriptedStream(listOf(call("search_web", "query", "해저 케이블 수리")))
            1 -> ScriptedStream(listOf(call("read_page", "url", web.asked)))
            else -> ScriptedStream(answer()).also(streams::put)
        }
    }

    /** 검색과 읽기를 마친 다음 답변. */
    fun awaitCall(): ScriptedStream =
        checkNotNull(streams.poll(20, SECONDS)) { "공급사를 부르지 않았다" }

    private fun call(name: String, parameter: String, value: String) =
        TextEvent.ToolCalls(listOf(ToolCall("call-$name", name, mapOf(parameter to value))), carry = null)

    companion object {
        fun done(text: String) = listOf(TextEvent.Delta(text), TextEvent.Completed)
    }
}

/** 어떤 검색어에도 [CABLE_URL] 하나를 찾고, 어떤 주소에서든 [CABLE_PAGE] 를 읽는 가짜 웹. 읽은 원문은 근거가 될 수 있다. */
class CableWeb {
    /** 모델이 읽어 달라고 할 주소. */
    @Volatile
    var asked = CABLE_URL

    /** 검색하는 동안 부른다. 첫 요청의 답을 받은 뒤이고 다음 요청을 보내기 전이다. */
    @Volatile
    var searching: () -> Unit = {}

    /** 실제로 읽은 주소. */
    val read = CopyOnWriteArrayList<String>()

    val search = object : SearchPort {
        override val provider = SearchProvider.FAKE

        override fun search(query: SearchQuery): SearchOutcome {
            searching()
            return SearchOutcome.Found(listOf(SearchResult(checkNotNull(WebUrl.parse(CABLE_URL)), "케이블 안내", "요약", null)))
        }
    }

    val pages = object : PagePort {
        override val provider = PageProvider.HTTP

        override fun read(url: WebUrl): PageOutcome {
            read += url.value
            return PageOutcome.Read(WebPage(url, "text/plain", "케이블 안내", publishedAt = null, CABLE_PAGE, truncated = false))
        }
    }
}
