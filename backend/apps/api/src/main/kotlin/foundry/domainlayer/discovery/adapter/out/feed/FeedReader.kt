package foundry.domainlayer.discovery.adapter.out.feed

import foundry.domainlayer.discovery.application.port.out.FeedOutcome
import foundry.domainlayer.discovery.application.port.out.FeedPort
import foundry.domainlayer.search.adapter.out.http.WebGet
import foundry.domainlayer.search.adapter.out.http.parsing
import foundry.domainlayer.search.domain.model.WebUrl

private const val ACCEPT = "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.9, */*;q=0.1"

/**
 * 등록한 주소의 피드를 읽는다. 다른 호스트로 옮겨 가면 등록하지 않은 주소라 따라가지 않는다.
 * 형식을 틀리게 적는 피드가 많아 Content-Type 은 보지 않는다. 피드가 아니면 [FeedParser] 가 거른다.
 */
internal class FeedReader(private val web: WebGet) : FeedPort {
    override fun read(url: String): FeedOutcome {
        val source = requireNotNull(WebUrl.parse(url)?.takeIf { it.secure }) { "등록할 때 검사한 주소가 아닙니다" }
        return web.get(
            source,
            ACCEPT,
            failed = { reason, _ -> FeedOutcome.Failed("FEED_$reason") },
            follows = { it.host == source.host },
        ) { _, reply ->
            val body = reply.body()
            parsing { FeedParser.parse(body) }
        }
    }
}
