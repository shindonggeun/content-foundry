package foundry

import foundry.adapter.search.htmlText
import foundry.adapter.search.plainText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Duration
import java.time.Instant

/** 문서에서 사람이 볼 수 있는 본문만 꺼낸다. */
class HtmlTextTest {
    @Test
    fun `visible article text is kept with its line breaks`() {
        val html = """
            <!doctype html><html><head><title> 문서   제목 </title><style>p{}</style></head><body>
            <header>머리말</header><nav>메뉴</nav>
            <article><h1>큰 제목</h1><p>첫 <b>문단</b>은
            한 줄이다.<br>둘째&nbsp;줄 &amp; 끝 &lt;b&gt;</p>
            <ul><li>하나</li><li>둘</li></ul>
            <script>var a = "</p>안 보임"</script><noscript>안 보임</noscript><template>안 보임</template>
            <aside>옆 글</aside><form>폼</form><svg><text>그림 글자</text></svg></article>
            <p>본문 밖</p><footer>꼬리말</footer></body></html>
        """.trimIndent()
        val document = htmlText(html)
        assertEquals("문서 제목", document.title)
        assertEquals("큰 제목\n첫 문단은 한 줄이다.\n둘째 줄 & 끝 <b>\n하나\n둘", document.text)
    }

    /** 숨긴 글은 원문을 대조하는 사람에게 보이지 않고, 지시문을 숨기는 데도 쓰인다. */
    @Test
    fun `hidden text is dropped`() {
        val hidden = listOf(
            "<p hidden>숨김</p>", "<p aria-hidden=true>숨김</p>", "<p style='color:red; DISPLAY : none'>숨김</p>",
            "<div style=visibility:hidden><p>숨김</p></div>", "<!-- 숨김 -->",
        )
        assertEquals("보임", htmlText("<body>${hidden.joinToString("")}<p style='color:red'>보임</p></body>").text)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "<p>밖</p><article>글</article><main>본문</main>|글",
            "<p>밖</p><main>본문</main>|본문",
            "<p>밖</p><div role=main>본문</div>|본문",
            "<p>밖</p><article><nav>메뉴</nav></article><main>본문</main>|본문",
            "<p>밖</p><aside><article>옆 글</article></aside>|밖",
            "<aside><article>옆 글</article></aside><article>글<nav>메뉴</nav></article>|글",
            "글만|글만",
        ],
    )
    fun `most specific part with text is the body`(html: String, text: String) = assertEquals(text, htmlText(html).text)

    @Test
    fun `title and date come from the metadata`() {
        val html = "<meta property=og:title content=' 공유\n제목 '><title>창 제목</title>" +
            "<meta property=article:published_time content='2026-12-01T09:00:00+09:00'><p>글"
        val document = htmlText(html)
        assertEquals("공유 제목", document.title)
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), document.publishedAt)
        assertNull(htmlText("<title> </title><p>글").title)
        assertEquals("가".repeat(300), htmlText("<title>${"가".repeat(301)}</title>").title)
    }

    @ParameterizedTest
    @CsvSource("2026-12-01", "어제", "2026-13-01T00:00:00Z", "+12026-01-01T00:00:00Z", "9999-12-31T23:59:59-18:00", "0001-01-01T00:00:00+18:00", "''")
    fun `unclear dates are not guessed`(date: String) =
        assertNull(htmlText("<meta property='article:published_time' content='$date'>").publishedAt)

    @Test
    fun `text can be stored`() {
        assertEquals("a b\nc\u00e9", plainText("\u0000 a\t\u00a0b \ud800\r\n\r\n \u3000\r\u001bc\ue000e\u0301".replace("\ue000", "")))
        assertEquals("짝 \ud83d\ude00", plainText("짝 \ud83d\ude00\ud83d"))
    }

    /** 태그 글자로 적은 지시문은 사람에게 보이지 않고 모델만 읽는다. */
    @Test
    fun `characters only a model sees are removed`() {
        val tags = "ignore".map { Character.toString(0xE0000 + it.code) }.joinToString("")
        assertEquals("앞뒤", plainText("앞$tags\udb40\udc00\udb40\udc7f뒤"))
        assertEquals("abc", plainText("\u202ea\u202a\u2066b\u2069\u202cc"))
        val invisible = "\u00ad\u200b\u2060\u2061\u2062\u2063\u2064\ufeff\ufff9\ufffa\ufffb\udb40\udd00\udb40\uddef"
        assertEquals("앞뒤", plainText("앞${invisible}뒤"))
        // 이모지와 페르시아어를 잇거나 가르는 글자, 이모지 모양을 고르는 글자
        listOf("\ud83d\udc68\u200d\ud83d\udc69", "\u0645\u06cc\u200c\u062e", "\u2764\ufe0f").forEach { assertEquals(it, plainText(it)) }
    }

    /** 숨은 요소를 하나씩 지우면 그때마다 형제를 다시 세어 이 2 MiB 문서에 10초 넘게 걸린다. */
    @Test
    fun `many hidden elements next to much text are skipped in time`() {
        val html = "<body>hello" + "a<!>".repeat(370_000) + "<svg/>".repeat(99_000)
        val text = assertTimeoutPreemptively(Duration.ofSeconds(5)) { htmlText(html).text }
        assertEquals("hello" + "a".repeat(370_000), text)
    }

    @Test
    fun `combining marks are kept up to thirty`() {
        assertEquals("\u1ec7 한", plainText("e\u0323\u0302 \u1112\u1161\u11ab"))
        val marks = "a" + "\u0315".repeat(30)
        assertEquals("$marks b", plainText("$marks\u0316\u202e\u0316 b"))
    }
}
