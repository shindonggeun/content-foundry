package foundry.domainlayer.discovery.adapter.out.feed

import foundry.domainlayer.discovery.application.port.out.FeedItem
import foundry.domainlayer.discovery.application.port.out.FeedOutcome
import foundry.domainlayer.discovery.domain.model.QUESTION_TEXT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.charset.Charset
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.writeText

/** 피드의 글은 아무나 만들 수 있다. P2-23 */
class FeedParserTest {
    @Test
    fun `rss items are read newest first with only title, link and date`() {
        val items = items(
            """
            <item><title>둘째</title><link> https://news.example/2 </link><guid>g2</guid>
              <pubDate>Mon, 01 Jun 2026 09:00:00 +0900</pubDate><description>본문은 읽지 않는다</description>
              <media:title xmlns:media="http://search.yahoo.com/mrss/">미디어 제목</media:title></item>
            <item><title>날짜 없음</title><link>https://news.example/0</link></item>
            <item><atom:link xmlns:atom="http://www.w3.org/2005/Atom" href="https://news.example/self"/>
              <title><![CDATA[첫째]]></title><guid>g3</guid><pubDate>Tue, 2 Jun 2026 00:00:00 GMT</pubDate></item>
            """,
        )
        assertEquals(listOf("첫째", "둘째", "날짜 없음"), items.map { it.title })
        assertEquals(listOf(null, "https://news.example/2", "https://news.example/0"), items.map { it.link })
        assertEquals(listOf("g3", "g2", "https://news.example/0"), items.map { it.id })
        assertEquals(
            listOf(Instant.parse("2026-06-02T00:00:00Z"), Instant.parse("2026-06-01T00:00:00Z"), null),
            items.map { it.publishedAt },
        )
    }

    @Test
    fun `atom entries are read`() {
        val feed = """
            <feed xmlns="http://www.w3.org/2005/Atom"><title>피드 제목</title>
              <entry><id>tag:example,2026:1</id>
                <title type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml">AI 는 <b>왜</b> 틀릴까</div></title>
                <link rel="self" href="https://news.example/self"/><link href="https://news.example/1"/>
                <updated>2026-06-02T00:00:00Z</updated><published>2026-06-01T09:00:00+09:00</published></entry>
            </feed>
        """
        val item = read(feed.toByteArray()).single()
        assertEquals("AI 는 왜 틀릴까", item.title)
        assertEquals("https://news.example/1", item.link)
        assertEquals("tag:example,2026:1", item.id)
        assertEquals(Instant.parse("2026-06-01T00:00:00Z"), item.publishedAt)
    }

    @Test
    fun `the encoding in the xml declaration is used`() {
        val xml = """<?xml version="1.0" encoding="EUC-KR"?>${rss("<item><title>한글 제목</title></item>")}"""
        assertEquals("한글 제목", read(xml.toByteArray(Charset.forName("EUC-KR"))).single().title)
    }

    @Test
    fun `hidden characters do not bring a tag back`() =
        assertEquals("제목", items("<item><title>&lt;&#x200B;img src=x onerror=alert(1)&gt;제목</title></item>").single().title)

    /** 제목은 후보의 질문이 된다. 직접 입력이 받지 않는 글자가 피드로 들어오면 안 된다. */
    @Test
    fun `titles become plain text that a candidate accepts`() {
        val titles = listOf(
            "&lt;b&gt;굵은&lt;/b&gt; 제목" to "굵은 제목",
            "AT&amp;amp;T 와 1 &lt; 2" to "AT&T 와 1 < 2",
            "&amp;lt;script&amp;gt;alert(1)&amp;lt;/script&amp;gt; 제목" to "alert(1) 제목",
            "앞\n  \t뒤" to "앞 뒤",
            "a\u202Eb\u2066c\u200Bd\uFEFF" to "abcd",
            "가족 👨‍👩‍👧" to "가족 👨‍👩‍👧",
            "가".repeat(300) to "가".repeat(200),
            "😀".repeat(300) to "😀".repeat(200),
        )
        val items = items(titles.joinToString("") { "<item><title>${it.first}</title></item>" })
        assertEquals(titles.map { it.second }, items.map { it.title })
        assertTrue(items.all { QUESTION_TEXT.matches(it.title) })
    }

    @Test
    fun `items without a usable title are skipped`() =
        assertEquals(emptyList<FeedItem>(), items("<item><guid>1</guid></item><item><title> &lt;p&gt; </title></item>"))

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Mon, 01 Jun 2026 09:00:00 KST", "Mon, 1 Jun 2026 09:00 +09:00", "Sun, 01 Jun 2026 09:00:00 +0900",
            "Mon, 01 Jun 2026 00:00:00 UT", "Sun, 31 May 2026 19:00:00 EST", "01 Jun 2026 00:00:00 Z",
            "2026-06-01T09:00:00+0900", "2026-06-01T09:00:00.000+09:00", "2026-06-01T00:00:00Z",
        ],
    )
    fun `dates are read in the forms feeds really use`(date: String) = assertEquals(
        Instant.parse("2026-06-01T00:00:00Z"), items("<item><title>제목</title><pubDate>$date</pubDate></item>").single().publishedAt,
    )

    @Test
    fun `blank lines before the xml declaration are allowed`() =
        assertEquals("제목", read(("\r\n <?xml version=\"1.0\"?>" + rss("<item><title>제목</title></item>")).toByteArray()).single().title)

    /** 링크는 화면에서 누를 수 있고, 시각은 DB 가 저장하지 못하면 작업 전체가 실패한다. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "<link>javascript:alert(1)</link>", "<link>https://news.example/a b</link>", "<link>/relative</link>",
            "<link>https://news.example@evil.example/</link>",
            "<pubDate>+999999999-12-31T23:59:59Z</pubDate>", "<pubDate>9999-12-31T23:59:59Z</pubDate>", "<pubDate>어제</pubDate>",
        ],
    )
    fun `unusable links and dates are dropped`(field: String) {
        val item = items("<item><title>제목</title>$field</item>").single()
        assertEquals(listOf(null, null), listOf(item.link, item.publishedAt))
    }

    /** 요약에 있는 것도 막는다. 제목만 보면 서버의 파일을 읽은 뒤에 버리는 셈이다. */
    @ParameterizedTest
    @ValueSource(strings = ["title", "description"])
    fun `external entities are never read`(field: String, @TempDir dir: Path) {
        val secret = dir.resolve("secret.txt").apply { writeText("SECRET") }
        val doctype = """<!DOCTYPE rss [<!ENTITY x SYSTEM "${secret.toUri()}">]>"""
        assertEquals("FEED_MALFORMED", failure(doctype + rss("<item><title>제목</title><$field>&x;</$field></item>")))
        assertEquals("FEED_MALFORMED", failure("""<!DOCTYPE rss SYSTEM "${secret.toUri()}">""" + rss("")))
    }

    @Test
    fun `entity bombs stop at the doctype`() {
        val bomb = (1..9).joinToString("") { n -> """<!ENTITY e$n "${"&e${n - 1};".repeat(10)}">""" }
        val feed = """<!DOCTYPE rss [<!ENTITY e0 "가나다라마바사">$bomb]>""" + rss("<item><title>&e9;</title></item>")
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { assertEquals("FEED_MALFORMED", failure(feed)) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "피드가 아님", "<rss><channel><item><title>끊김", "<rss><item></rss>",
            "<rss><channel><item><title>&undeclared;</title></item></channel></rss>",
        ],
    )
    fun `broken xml is a failure and not an exception`(feed: String) = assertEquals("FEED_MALFORMED", failure(feed))

    @Test
    fun `a page that is not a feed is a failure`() = assertEquals("FEED_UNSUPPORTED", failure("<html><body/></html>"))

    @Test
    fun `an empty feed is read`() = assertEquals(emptyList<FeedItem>(), items(""))

    /** 길이의 제곱만큼 걸리면 피드 하나가 모든 채널의 수집을 막는다. */
    @ParameterizedTest
    @ValueSource(strings = ["<title>%s</title>", "<title>제목</title><pubDate>%s</pubDate>"])
    fun `repeated text does not take long`(fields: String) {
        listOf("&lt;!--", "&lt;a", "abcd").forEach {
            val item = "<item>${fields.format(it.repeat(1000))}</item>"
            assertTimeoutPreemptively(Duration.ofSeconds(3)) { items(item.repeat(500)) }
        }
    }

    @Test
    fun `huge feeds and fields are cut`() {
        val many = (1..2000).joinToString("") { "<item><title>제목 $it</title></item>" }
        assertEquals(500, items(many).size)
        val long = items("<item><guid>${"g".repeat(100_000)}</guid><title>제목</title></item>").single()
        assertEquals(4000, long.id.length)
    }

    private fun rss(items: String) = """<rss version="2.0"><channel><title>피드 제목</title>$items</channel></rss>"""

    private fun items(items: String) = read(rss(items).toByteArray())

    private fun read(feed: ByteArray): List<FeedItem> = when (val outcome = FeedParser.parse(feed)) {
        is FeedOutcome.Read -> outcome.items
        is FeedOutcome.Failed -> error(outcome.code)
    }

    private fun failure(feed: String): String = (FeedParser.parse(feed.toByteArray()) as FeedOutcome.Failed).code
}
