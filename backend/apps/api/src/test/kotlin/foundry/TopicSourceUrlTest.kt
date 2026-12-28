package foundry

import foundry.application.discovery.feedUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** 등록할 때의 주소 검사. 이름이 내부 주소로 풀리는지는 접속하는 쪽이 본다. P2-22 */
class TopicSourceUrlTest {
    @ParameterizedTest
    @CsvSource(
        "https://news.example/rss, https://news.example/rss",
        "HTTPS://News.Example:443, https://news.example/",
        "https://news.example/rss?a=1&b=%20#top, https://news.example/rss?a=1&b=%20",
        "https://news.example/소재, https://news.example/%EC%86%8C%EC%9E%AC",
    )
    fun `one address has one form`(raw: String, stored: String) = assertEquals(stored, feedUrl(raw))

    @ParameterizedTest
    @ValueSource(
        strings = [
            "http://news.example/rss", "file:///etc/passwd", "news.example/rss", "https:news.example", "https:///rss",
            "https://user:pw@news.example/rss", "https://news.example:8443/rss", "https://news.example/a b",
            "https://localhost/rss", "https://metadata/rss",
            "https://127.0.0.1/rss", "https://10.0.0.1/rss", "https://169.254.169.254/latest", "https://[::1]/rss",
            "https://2130706433/rss", "https://127.1/rss", "https://0x7f.0.0.1/rss", "https://news.example./rss",
        ],
    )
    fun `anything but a plain https name is refused`(raw: String) = assertNull(feedUrl(raw))

    @Test
    fun `a name longer than dns allows is refused`() = assertNull(feedUrl("https://${"a.".repeat(1000)}example/rss"))
}
