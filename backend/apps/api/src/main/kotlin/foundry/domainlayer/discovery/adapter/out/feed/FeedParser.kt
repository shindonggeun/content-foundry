package foundry.domainlayer.discovery.adapter.out.feed

import foundry.domainlayer.discovery.application.port.out.FeedItem
import foundry.domainlayer.discovery.application.port.out.FeedOutcome
import foundry.domainlayer.discovery.domain.model.LINK_TEXT
import foundry.domainlayer.discovery.domain.model.MAX_QUESTION_LENGTH
import foundry.domainlayer.discovery.domain.model.MAX_URL_LENGTH
import org.springframework.web.util.HtmlUtils
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale
import javax.xml.namespace.QName
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

/** 피드 하나에서 읽는 항목 수와 글자 수. 넘는 것은 버린다. */
private const val MAX_FEED_ITEMS = 500
private const val MAX_TEXT_LENGTH = 4000
private const val MAX_DATE_LENGTH = 64

private const val ATOM = "http://www.w3.org/2005/Atom"

private val BLANK_BYTES = " \t\r\n".map(Char::code)
/** 닫지 않은 주석은 끝까지 하나로 본다. 되풀이해 적으면 그때마다 끝까지 찾아 길이의 제곱만큼 걸린다. */
private val TAG = Regex("""<!--.*?(?:-->|\z)|</?[A-Za-z][^<>]*>""", RegexOption.DOT_MATCHES_ALL)
private val SPACES = Regex("""(?U)\s+""")

/** 화면에 보이지 않거나 글의 방향을 뒤집는 글자. U+200D 는 이모지가 쓴다. */
private val HIDDEN = Regex("""[\p{Cc}\p{Cs}\p{Cf}\x{E0000}-\x{E007F}&&[^\x{200D}]]""")

/** 피드가 적은 시각은 믿을 수 없다. DB 가 저장하지 못하는 해도 적을 수 있다. */
private val PLAUSIBLE = Instant.parse("1990-01-01T00:00:00Z")..Instant.parse("2100-01-01T00:00:00Z")
private val DATE_FORMATS = listOf(
    DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d MMM yyyy HH:mm[:ss] XX").toFormatter(Locale.ENGLISH),
    DateTimeFormatterBuilder().append(DateTimeFormatter.ISO_LOCAL_DATE_TIME).appendPattern("XX").toFormatter(Locale.ROOT),
)

/** 요일은 틀리게 적은 피드가 있어 보지 않는다. */
private val WEEKDAY = Regex("""^[A-Za-z]+,\s*""")
private val OFFSET_WITH_COLON = Regex("""([+-]\d\d):(\d\d)$""")
private val ZONE_NAME = Regex("""[A-Za-z]+$""")

/** RFC 822 의 시간대 이름과, 한국과 일본의 피드가 쓰는 것. */
private val ZONE_OFFSETS = mapOf(
    "GMT" to "Z", "UTC" to "Z", "UT" to "Z", "KST" to "+0900", "JST" to "+0900",
    "EST" to "-0500", "EDT" to "-0400", "CST" to "-0600", "CDT" to "-0500",
    "MST" to "-0700", "MDT" to "-0600", "PST" to "-0800", "PDT" to "-0700",
)

/** 읽는 형식. 이름 공간까지 본다. `media:title` 이나 `atom:link` 는 항목의 제목과 링크가 아니다. */
private enum class Format(val root: QName, val item: QName) {
    RSS(QName("rss"), QName("item")),
    ATOM_1(QName(ATOM, "feed"), QName(ATOM, "entry")),
}

/**
 * RSS 2.0 과 Atom 을 읽는다. 아무나 만들 수 있는 글로 본다.
 *
 * DOCTYPE 이 있으면 읽지 않는다. 외부 엔터티로 서버의 파일이나 내부 주소를 읽거나, 엔터티를 겹쳐 메모리를 채울 수 있다.
 */
internal object FeedParser {
    private val factory = XMLInputFactory.newDefaultFactory().apply {
        setProperty(XMLInputFactory.SUPPORT_DTD, false)
        setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
    }

    fun parse(body: ByteArray): FeedOutcome = try {
        // XML 선언 앞의 빈 줄은 표준에 어긋나지만 흔하다
        val start = body.indexOfFirst { it.toInt() !in BLANK_BYTES }.coerceAtLeast(0)
        read(factory.createXMLStreamReader(body.inputStream(start, body.size - start)))
    } catch (_: XMLStreamException) {
        FeedOutcome.Failed("FEED_MALFORMED")
    }

    private fun read(xml: XMLStreamReader): FeedOutcome {
        while (xml.next() != XMLStreamConstants.START_ELEMENT) {
            if (xml.eventType == XMLStreamConstants.DTD) return FeedOutcome.Failed("FEED_MALFORMED")
        }
        val format = Format.entries.find { it.root == xml.name } ?: return FeedOutcome.Failed("FEED_UNSUPPORTED")
        val items = mutableListOf<FeedItem>()
        while (xml.hasNext() && items.size < MAX_FEED_ITEMS) {
            if (xml.next() == XMLStreamConstants.START_ELEMENT && xml.name == format.item) xml.item()?.let(items::add)
        }
        return FeedOutcome.Read(items.sortedWith(compareByDescending(nullsFirst()) { it.publishedAt }))
    }

    /** 항목이 끝날 때까지 읽는다. 제목이 없으면 null. */
    private fun XMLStreamReader.item(): FeedItem? {
        val namespace = name.namespaceURI
        val fields = mutableMapOf<String, String>()
        // 자식은 text() 가 끝까지 읽으므로 여기서 만나는 끝은 항목의 끝이다
        while (next() != XMLStreamConstants.END_ELEMENT) {
            if (!isStartElement) continue
            val field = name
            val href = getAttributeValue(null, "href").takeIf { getAttributeValue(null, "rel") in setOf(null, "alternate") }
            val text = text()
            if (field.namespaceURI != namespace) continue
            (href ?: text).trim().ifEmpty { null }?.let { fields.putIfAbsent(field.localPart, it) }
        }
        val title = fields["title"]?.let(::plainTitle) ?: return null
        val link = fields["link"]?.takeIf { it.length <= MAX_URL_LENGTH && LINK_TEXT.matches(it) }
        return FeedItem(
            id = fields["guid"] ?: fields["id"] ?: link ?: title,
            title = title,
            link = link,
            publishedAt = instant(fields["pubDate"] ?: fields["published"] ?: fields["updated"]),
        )
    }

    /** 지금 요소가 끝날 때까지 읽는다. Atom 의 제목은 안에 XHTML 이 있을 수 있어 자식의 글도 담는다. */
    private fun XMLStreamReader.text(): String {
        val text = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (next()) {
                XMLStreamConstants.START_ELEMENT -> depth++
                XMLStreamConstants.END_ELEMENT -> depth--
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA ->
                    if (text.length < MAX_TEXT_LENGTH) text.append(this.text.take(MAX_TEXT_LENGTH - text.length))
            }
        }
        return text.toString()
    }

    /** 제목의 HTML 을 걷어 내고 후보의 질문이 받는 글자만 남긴다. 남는 것이 없으면 null. */
    private fun plainTitle(raw: String): String? {
        // 태그를 문자 참조로 적은 피드가 있어 풀어 낸 뒤 한 번 더 뗀다. 숨은 글자를 먼저 지워야 태그가 되살아나지 않는다
        val text = HtmlUtils.htmlUnescape(raw.replace(TAG, "")).replace(SPACES, " ").replace(HIDDEN, "")
            .replace(TAG, "").replace(SPACES, " ").trim()
        val end = minOf(MAX_QUESTION_LENGTH, text.codePointCount(0, text.length))
        return text.substring(0, text.offsetByCodePoints(0, end)).trim().ifEmpty { null }
    }

    private fun instant(raw: String?): Instant? {
        val text = raw?.takeIf { it.length <= MAX_DATE_LENGTH }?.replace(WEEKDAY, "")?.replace(OFFSET_WITH_COLON, "$1$2")
            ?.replace(ZONE_NAME) { ZONE_OFFSETS[it.value.uppercase()] ?: it.value } ?: return null
        return DATE_FORMATS.firstNotNullOfOrNull { format ->
            try {
                format.parse(text, OffsetDateTime::from).toInstant()
            } catch (_: DateTimeException) {
                null
            }
        }?.takeIf { it in PLAUSIBLE }
    }
}
