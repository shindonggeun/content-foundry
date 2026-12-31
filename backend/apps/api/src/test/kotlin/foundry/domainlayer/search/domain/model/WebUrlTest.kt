package foundry.domainlayer.search.domain.model

import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URLEncoder
import java.text.Normalizer

/** P2-26, P2-28. 접속하기 전에 주소의 모양으로 걸러지는 것. */
class WebUrlTest {
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "https://example.com|https://example.com/",
            "HTTPS://Example.COM/Path?Q=1#part|https://example.com/Path?Q=1",
            "https://example.com:443/a|https://example.com/a",
            "http://example.com:80|http://example.com/",
            "https://example.com?q=1|https://example.com/?q=1",
            "https://ko.example.org/위키/한글?검색=값|https://ko.example.org/%EC%9C%84%ED%82%A4/%ED%95%9C%EA%B8%80?%EA%B2%80%EC%83%89=%EA%B0%92",
            "https://xn--bj0bj06e.example.xn--3e0b707e/|https://xn--bj0bj06e.example.xn--3e0b707e/",
            "https://a-b.1.example.com/%0d%0a|https://a-b.1.example.com/%0d%0a",
        ],
    )
    fun `web addresses are normalized`(raw: String, expected: String) {
        val url = WebUrl.parse(raw)
        assertEquals(expected, url?.value)
        assertEquals(url, WebUrl.parse(expected), "한 번 더 정규화해도 같다")
        assertTrue(CLAIM_PACK_URL.matches(expected), "claim-pack 의 evidence.url 로 쓸 수 있다")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // 숫자로 적은 IPv4 의 여러 모양
            "http://127.0.0.1/", "http://127.1/", "http://2130706433/", "http://0x7f000001/", "http://0x7f.0.0.1/",
            "http://0177.0.0.1/", "http://1.2.3.4.5/", "http://127.0.0.0x1/", "http://example.com.127/",
            "http://[::1]/", "http://[::ffff:127.0.0.1]/", "http://[fe80::1%25eth0]/",
            // 내부에서만 풀리는 이름
            "http://localhost/", "http://searxng/", "http://searxng:8080/", "http://example.com./", "http://.example.com/",
            "http://a..example.com/", "http://a_b.example.com/", "http://-a.example.com/",
            // 사용자 정보와 포트
            "http://user@example.com/", "http://user:pass@example.com/", "http://example.com@127.0.0.1/",
            "http://example.com:8080/", "https://example.com:80/", "http://example.com:/", "http://example.com:080/",
            // 다른 스킴
            "ftp://example.com/", "file:///etc/passwd", "gopher://example.com/", "javascript:alert(1)", "//example.com/",
            "example.com", "http:example.com", "http:///a", "http://",
            "http://example.com/a b", " http://example.com/", "http://example.com\\@a.com/",
            // 이름의 ASCII 가 아닌 글자. K 는 정규화하면 k 가 된다
            "http://한글.example.com/", "http://\u212Aelvin.example.com/", "http://example\u3002com/", "http://exam\uFF50le.com/",
            "",
        ],
    )
    fun `anything else is refused`(raw: String) = assertNull(WebUrl.parse(raw))

    @Test
    fun `characters that could break the request line are refused`() {
        listOf("\r\nX: y", "\n", "\r", "\t", "\u0000", "\u0085", "\u2028", "\u3000", "\ud800", "\udc00a").forEach {
            assertNull(WebUrl.parse("http://example.com/$it"), "경로 ${it.map(Char::code)}")
            assertNull(WebUrl.parse("http://exam${it}ple.com/"), "이름 ${it.map(Char::code)}")
        }
    }

    @Test
    fun `length is limited after encoding`() {
        val base = "https://example.com/"
        assertNotNull(WebUrl.parse(base + "a".repeat(2048 - base.length)))
        assertNull(WebUrl.parse(base + "a".repeat(2049 - base.length)))
        assertNull(WebUrl.parse(base + "가".repeat(300)))
        assertNull(WebUrl.parse("https://${"a".repeat(64)}.com/"))
        assertNull(WebUrl.parse("https://${"a.".repeat(126)}com/"))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        nullValues = ["없음"],
        value = [
            "/b|https://example.com/b",
            "b?x=1|https://example.com/dir/b?x=1",
            "?y=2|https://example.com/dir/a?y=2",
            "#top|https://example.com/dir/a?x=0",
            "//other.example.org/c|https://other.example.org/c",
            "http://other.example.org|http://other.example.org/",
            "/한글|https://example.com/%ED%95%9C%EA%B8%80",
            "//127.0.0.1/|없음",
            "http://[::1]/|없음",
            "http:b|없음",
            "mailto:a@example.com|없음",
            "/a b|없음",
        ],
    )
    fun `redirect target goes through the same rules`(location: String, expected: String?) =
        assertEquals(expected, WebUrl.parse("https://example.com/dir/a?x=0")!!.resolve(location)?.value)

    @Test
    fun `written addresses are found with and without what follows them`() {
        fun found(text: String) = WebUrl.findIn(text).map { it.value }
        assertTrue("https://example.com/a" in found("이 글(https://example.com/a)을 읽어줘."))
        assertTrue("https://example.com/a" in found("https://example.com/a를 요약해줘"))
        assertTrue("https://example.com/" in found("https://example.com을 읽어줘"))
        assertTrue("https://example.com/a_(b)" in found("[글](https://example.com/a_(b))."))
        assertTrue("https://ko.example.org/%ED%95%9C%EA%B8%80" in found("https://ko.example.org/한글\n둘째 줄"))
        assertEquals(setOf("https://a.example.com/", "http://b.example.com/x"), found("HTTPS://a.example.com http://b.example.com/x").toSet())
        assertEquals(emptyList<String>(), found("example.com 과 http://localhost/ 그리고 http://10.0.0.1/"))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "https://ko.example.org/wiki/해저케이블을 요약해줘", "https://ko.example.org/wiki/해저케이블에서는 뭐라고 해?",
            "이 글(https://ko.example.org/wiki/해저케이블)을 읽어줘", "(https://ko.example.org/wiki/해저케이블을).",
        ],
    )
    fun `particle after a korean address can be dropped`(text: String) {
        val found = WebUrl.findIn(text)
        assertTrue(WebUrl.parse("https://ko.example.org/wiki/해저케이블") in found, "$found")
        assertFalse(WebUrl.parse("https://ko.example.org/wiki/해") in found, "세 글자까지만 뗀다")
    }

    /** 앞부분만 잘라 만든 주소까지 허용하면 모델이 사용자가 적지 않은 곳을 고를 수 있다. */
    @Test
    fun `other addresses on the same site are not found`() {
        val found = WebUrl.findIn("https://example.com/a/b?token=x1").map { it.value }
        assertEquals(listOf("https://example.com/a/b?token=x1"), found)
    }

    /** 거절할 주소를 고르는 쪽은 놓치지 않는 것이 먼저다. 같은 사이트의 다른 글은 막지 않는다. */
    @ParameterizedTest
    @CsvSource(
        delimiterString = "->",
        value = [
            "http://example.com:80/a. -> true", "example.com/a#part -> true", "https://example.com/A?q=1 -> true",
            "https://example.com/a/b -> true", "https://example.com/%61 -> true", "100% example.com/%zz/a example.com/a -> true",
            "example.com -> false", "https://example.com/b -> false", "https://example.org/a -> false", "https://example.com:8080/a -> false",
        ],
    )
    fun `a mention is looked for widely`(text: String, mentioned: Boolean) =
        assertEquals(mentioned, WebUrl.parse("https://example.com/a?x=1")!!.isMentionedIn(text))

    /** 자모를 나눠 적어도 같은 주소다. */
    @Test
    fun `a mention in decomposed korean is found`() {
        val url = WebUrl.parse("https://example.com/한글")!!
        val decomposed = Normalizer.normalize("한글", Normalizer.Form.NFD)
        assertTrue(url.isMentionedIn("example.com/$decomposed"))
        assertTrue(url.isMentionedIn("example.com/${URLEncoder.encode(decomposed, Charsets.UTF_8)}"))
    }

    @Test
    fun `same address has the same hash`() {
        val url = WebUrl.parse("https://example.com/a")!!
        assertEquals(url, WebUrl.parse("HTTPS://EXAMPLE.com:443/a#x"))
        assertEquals(url.hash, WebUrl.parse("https://example.com/a#y")!!.hash)
        assertEquals(64, url.hash.length)
    }

    private companion object {
        val CLAIM_PACK_URL = Regex(Contracts.read("claim-pack.schema.json").findValue("url")!!["pattern"].asString())
    }
}
