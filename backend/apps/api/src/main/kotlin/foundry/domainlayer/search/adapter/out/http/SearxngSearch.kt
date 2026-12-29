package foundry.domainlayer.search.adapter.out.http

import foundry.domainlayer.search.application.port.out.SearchPort
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.SearchResult
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.UnresponsiveEngine
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.error.kinds
import foundry.global.transaction.requireNoTransaction
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import java.util.concurrent.TimeoutException

private val TOTAL_LIMIT = Duration.ofSeconds(10)
private val CONNECT_LIMIT = Duration.ofSeconds(3)
private const val MAX_RESPONSE_BYTES = 1024 * 1024
private const val MAX_ENGINES = 20

/**
 * 우리 SearXNG 의 JSON 검색. [base] 는 운영자가 설정으로 정하므로 내부 주소여도 된다. 원문 읽기의 주소 규칙과 무관하다.
 * 검색어는 로그에 남기지 않는다.
 */
internal class SearxngSearch(base: URI, private val limit: Duration = TOTAL_LIMIT) : SearchPort {
    private val log = LoggerFactory.getLogger(javaClass)
    private val json = JsonMapper.builder().build()
    private val endpoint = base.resolve("/search")
    private val client = HttpClient.newBuilder()
        // 기본값이면 평문 요청에 h2c 업그레이드 헤더를 붙인다
        .version(HttpClient.Version.HTTP_1_1)
        // 따라가면 검색어가 설정하지 않은 곳으로 나간다
        .followRedirects(HttpClient.Redirect.NEVER)
        .proxy(HttpClient.Builder.NO_PROXY)
        .connectTimeout(CONNECT_LIMIT)
        .build()

    override val provider = SearchProvider.SEARXNG

    override fun search(query: SearchQuery): SearchOutcome {
        requireNoTransaction()
        return try {
            within(limit) { request(query) }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            SearchOutcome.Failed(ToolFailure.SEARCH_UNAVAILABLE)
        } catch (e: TimeoutException) {
            unavailable(e)
        } catch (e: IOException) {
            unavailable(e)
        } catch (e: Throwable) {
            log.error("검색하다가 실패했습니다 cause={}", e.kinds())
            SearchOutcome.Failed(ToolFailure.TOOL_ERROR)
        }
    }

    private fun unavailable(e: Exception): SearchOutcome {
        log.warn("검색 서버의 응답을 받지 못했습니다 cause={}", e.kinds())
        return SearchOutcome.Failed(ToolFailure.SEARCH_UNAVAILABLE)
    }

    private fun request(query: SearchQuery): SearchOutcome {
        val form = "q=${URLEncoder.encode(query.value, Charsets.UTF_8)}&format=json&pageno=1&safesearch=1"
        val request = HttpRequest.newBuilder(endpoint)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(BodyPublishers.ofString(form))
            .build()
        val response = client.send(request, BodyHandlers.ofInputStream())
        val status = response.statusCode()
        val body = response.body().use { if (status == 200) it.readNBytes(MAX_RESPONSE_BYTES + 1) else ByteArray(0) }
        if (status != 200) {
            log.warn("검색 서버가 HTTP {} 로 답했습니다", status)
            val reason = if (status in 300..499) ToolFailure.SEARCH_REJECTED else ToolFailure.SEARCH_UNAVAILABLE
            return SearchOutcome.Failed(reason, status)
        }
        return outcome(if (body.size > MAX_RESPONSE_BYTES) null else parse(body))
    }

    private fun outcome(root: JsonNode?): SearchOutcome {
        val found = root?.get("results")?.takeIf { it.isArray }
        if (found == null) {
            log.warn("검색 서버의 응답을 읽을 수 없습니다")
            return SearchOutcome.Failed(ToolFailure.SEARCH_UNAVAILABLE)
        }
        val results = found.values().mapNotNull(::result).distinctBy { it.url }.take(SearchOutcome.MAX_RESULTS)
        // [["엔진", "이유"], …]
        val unresponsive = root.path("unresponsive_engines").values().take(MAX_ENGINES)
            .map { UnresponsiveEngine(it.path(0).text(), it.path(1).text()) }
        return if (results.isEmpty() && unresponsive.isNotEmpty()) {
            SearchOutcome.Failed(ToolFailure.ENGINES_FAILED, unresponsive = unresponsive)
        } else {
            SearchOutcome.Found(results, unresponsive)
        }
    }

    /** 읽을 수 없는 모양의 주소는 버린다. */
    private fun result(node: JsonNode): SearchResult? = WebUrl.parse(node.path("url").text())?.let { url ->
        SearchResult(url, node.path("title").text(), node.path("content").text(), node.path("engine").text())
    }

    private fun parse(body: ByteArray): JsonNode? = try {
        json.readTree(body)
    } catch (_: JacksonException) {
        null
    }

    /** 문자열이 아니면 비어 있다. */
    private fun JsonNode.text(): String = if (isString) stringValue() else ""
}
