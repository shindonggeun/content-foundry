package foundry.domainlayer.search.adapter.out.http

import foundry.domainlayer.search.application.port.out.PagePort
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.search.domain.model.cutTo
import java.nio.charset.Charset

private const val META_BYTES = 1024
private const val ACCEPT = "text/html, application/xhtml+xml, text/plain;q=0.8"
private const val PLAIN_TEXT = "text/plain"
private val MEDIA_TYPES = setOf("text/html", "application/xhtml+xml", PLAIN_TEXT)

private val CHARSET = Regex("""(?i);\s*charset\s*=\s*["']?([^\s;"']+)""")
private val META_CHARSET = Regex("""(?i)<meta[^>]+charset\s*=\s*["']?\s*([^\s;"'/>]+)""")
private val CHARSETS: Map<String, Charset> = mapOf(
    Charsets.UTF_8 to "utf-8 utf8",
    // EUC-KR 이라고 적은 문서도 대개 이 확장 글자를 쓴다. 브라우저도 이렇게 읽는다
    Charset.forName("x-windows-949") to "euc-kr ks_c_5601-1987 ksc5601 korean windows-949 x-windows-949 cp949 ms949",
    Charset.forName("windows-1252") to "windows-1252 cp1252 iso-8859-1 latin1 us-ascii ascii",
).flatMap { (charset, names) -> names.split(' ').map { it to charset } }.toMap()

/** 웹 문서를 읽어 글만 남긴다. 주소는 모델이 고른다. */
internal class PageFetcher(private val web: WebGet) : PagePort {
    override val provider = PageProvider.HTTP

    override fun read(url: WebUrl): PageOutcome =
        web.get(url, ACCEPT, PageOutcome::Failed) { finalUrl, reply -> PageOutcome.Read(page(finalUrl, reply)) }

    private fun page(url: WebUrl, reply: HttpReply): WebPage {
        val contentType = reply.header("content-type").orEmpty()
        val mediaType = contentType.substringBefore(';').trim().lowercase()
        if (mediaType !in MEDIA_TYPES) throw ReadFailure(ToolFailure.UNSUPPORTED_TYPE)
        val body = reply.body()
        val charset = CHARSET.find(contentType)
            ?: META_CHARSET.find(String(body, 0, minOf(body.size, META_BYTES), Charsets.ISO_8859_1))
                .takeIf { mediaType != PLAIN_TEXT }
        val source = String(body, charsetOf(charset?.groupValues?.get(1))).removePrefix("\uFEFF")
        val document = parsing { if (mediaType == PLAIN_TEXT) HtmlText(null, null, plainText(source)) else htmlText(source) }
        if (document.text.isEmpty()) throw ReadFailure(ToolFailure.NO_TEXT)
        val text = document.text.cutTo(WebPage.MAX_CHARS)
        return WebPage(url, mediaType, document.title, document.publishedAt, text, text.length < document.text.length)
    }

    private fun charsetOf(name: String?): Charset =
        if (name == null) Charsets.UTF_8 else CHARSETS[name.lowercase()] ?: throw ReadFailure(ToolFailure.UNSUPPORTED_TYPE)
}
