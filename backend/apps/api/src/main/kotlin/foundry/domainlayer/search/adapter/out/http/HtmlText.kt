package foundry.domainlayer.search.adapter.out.http

import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.oneLine
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.parser.StreamParser
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeFilter.FilterResult
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

private const val MAX_TITLE_CHARS = 300
private const val MAX_ELEMENTS = 100_000

/** 본문이 아니거나 화면에 보이지 않는 것. 숨긴 글은 사람이 원문을 대조할 때 찾을 수 없다. */
private const val NOT_CONTENT =
    "script, style, noscript, template, svg, canvas, iframe, form, nav, header, footer, aside, [hidden], [aria-hidden=true]"
private val HIDDEN_STYLE = Regex("""(?i)(?:display\s*:\s*none|visibility\s*:\s*hidden)""")
private val LINE_BREAK = Regex("""[\r\n]+""")

/** 앞의 것이 비어 있으면 다음 것을 본다. */
private val ROOTS = listOf("article", "main, [role=main]", "body")

/** 문서에서 꺼낸 것. [text] 가 비어 있을 수 있다. */
internal class HtmlText(val title: String?, val publishedAt: Instant?, val text: String)

internal fun htmlText(html: String): HtmlText {
    val document = parse(html)
    val title = document.meta("og:title") ?: document.title()
    val publishedAt = document.meta("article:published_time")?.let(::instantOrNull)
    val hidden = document.hidden()
    val text = ROOTS.firstNotNullOfOrNull { root ->
        document.firstVisible(root, hidden)?.let { plainText(it.lines(hidden)) }?.ifEmpty { null }
    }
    return HtmlText(oneLine(title, MAX_TITLE_CHARS).ifEmpty { null }, publishedAt, text.orEmpty())
}

/** 태그를 일부러 어긋나게 쓴 2 MiB 문서는 요소 200만 개와 힙 300 MiB 를 만든다. 만드는 동안 세어 그 전에 멈춘다. */
private fun parse(html: String): Document = StreamParser(Parser.htmlParser()).parse(html, "").use { parser ->
    if (parser.iterator().asSequence().drop(MAX_ELEMENTS).any()) throw ReadFailure(ToolFailure.TOO_LARGE)
    parser.document()
}

/** 줄마다 공백을 정리하고 빈 줄은 버린다. */
internal fun plainText(text: String): String =
    text.lineSequence().map(::oneLine).filter { it.isNotEmpty() }.joinToString("\n")

private fun Document.meta(property: String): String? =
    selectFirst("meta[property=$property]")?.attr("content")?.ifBlank { null }

/** 연도가 네 자리를 넘으면 PostgreSQL 이 저장하지 못할 수 있다. */
private fun instantOrNull(text: String): Instant? = try {
    OffsetDateTime.parse(text.trim()).withOffsetSameInstant(ZoneOffset.UTC).takeIf { it.year in 1..9999 }?.toInstant()
} catch (_: DateTimeParseException) {
    null
}

/** 지우지 않고 건너뛸 요소. 하나를 지울 때마다 jsoup 이 형제의 번호를 다시 매겨 문서 크기의 제곱만큼 걸린다. */
private fun Document.hidden(): Set<Node> {
    val hidden = select(NOT_CONTENT).toHashSet<Node>()
    return select("[style]").filterTo(hidden) { HIDDEN_STYLE.containsMatchIn(it.attr("style")) }
}

private fun Document.firstVisible(query: String, hidden: Set<Node>): Element? {
    val matches = select(query).toHashSet<Node>()
    var found: Element? = null
    filter { node, _ ->
        when (node) {
            in hidden -> FilterResult.SKIP_ENTIRELY
            in matches -> FilterResult.STOP.also { found = node as Element }
            else -> FilterResult.CONTINUE
        }
    }
    return found
}

/** 블록의 경계만 줄바꿈으로 남긴다. HTML 원문의 줄바꿈은 공백이다. */
private fun Element.lines(hidden: Set<Node>): String {
    val text = StringBuilder()
    filter(object : NodeFilter {
        override fun head(node: Node, depth: Int): FilterResult {
            if (node in hidden) return FilterResult.SKIP_ENTIRELY
            if (node is TextNode) text.append(node.wholeText.replace(LINE_BREAK, " ")) else breakLine(node)
            return FilterResult.CONTINUE
        }

        override fun tail(node: Node, depth: Int): FilterResult {
            breakLine(node)
            return FilterResult.CONTINUE
        }

        private fun breakLine(node: Node) {
            if (node is Element && (node.isBlock || node.normalName() == "br")) text.append('\n')
        }
    })
    return text.toString()
}
