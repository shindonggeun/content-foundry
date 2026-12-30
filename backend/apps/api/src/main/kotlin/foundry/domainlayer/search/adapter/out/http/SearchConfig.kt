package foundry.domainlayer.search.adapter.out.http

import foundry.domainlayer.search.adapter.out.fake.FakePages
import foundry.domainlayer.search.adapter.out.fake.FakeSearch
import foundry.domainlayer.search.application.port.out.HostedSearch
import foundry.domainlayer.search.application.port.out.PagePort
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.application.port.out.SearchPort
import foundry.domainlayer.search.application.service.SearchTools
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.domain.model.TextProvider
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.net.URI
import java.net.URISyntaxException

enum class SearchMode { OFF, FAKE, SEARXNG, CHATGPT }

/** 모르는 값이면 기동하지 않는다. */
@ConfigurationProperties("foundry.search")
class SearchSettings(val provider: SearchMode, val searxngUrl: String) {
    init {
        // 다른 자리의 값을 잘못 적었을 수 있어 문장에 넣지 않는다
        require(provider != SearchMode.SEARXNG || isBaseUrl(searxngUrl)) {
            "SEARCH_PROVIDER 가 searxng 면 SEARXNG_URL 에 http(s)://호스트[:포트] 가 필요합니다"
        }
    }

    private fun isBaseUrl(text: String): Boolean = try {
        val url = URI(text)
        url.scheme in setOf("http", "https") && url.host != null && url.rawUserInfo == null &&
            (url.port == -1 || url.port in 1..65535) &&
            url.rawPath in setOf("", "/") && url.rawQuery == null && url.rawFragment == null
    } catch (_: URISyntaxException) {
        false
    }
}

/** 검색과 읽기는 함께 켜지고 함께 꺼진다. 꺼져 있으면 빈이 모두 null 이고 대화는 도구 없이 답한다. */
@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(SearchSettings::class)
class SearchConfig {
    @Bean
    fun searchPort(settings: SearchSettings, text: TextPort): SearchPort? = when (settings.provider) {
        SearchMode.OFF -> null
        SearchMode.CHATGPT -> {
            require(text.provider == TextProvider.CHATGPT) { "SEARCH_PROVIDER=chatgpt 에는 TEXT_PROVIDER=chatgpt 가 필요합니다" }
            null
        }
        SearchMode.FAKE ->
            if (text.provider == TextProvider.FAKE) {
                FakeSearch()
            } else {
                // 가짜 자료가 실제 모델의 답에 섞이지 않게 한다
                LoggerFactory.getLogger(javaClass).warn("SEARCH_PROVIDER 가 fake 라 {} 대화에는 검색 도구를 주지 않습니다", text.provider)
                null
            }
        SearchMode.SEARXNG -> SearxngSearch(URI(settings.searxngUrl))
    }

    @Bean
    fun pagePort(search: SearchPort?, settings: SearchSettings): PagePort? = when {
        settings.provider == SearchMode.CHATGPT -> PageFetcher(webGet())
        search == null -> null
        search.provider == SearchProvider.FAKE -> FakePages()
        else -> PageFetcher(webGet())
    }

    @Bean
    fun searchTools(settings: SearchSettings, search: SearchPort?, pages: PagePort?, log: SearchLog): SearchTools? {
        val source = if (settings.provider == SearchMode.CHATGPT) HostedSearch else search ?: return null
        return SearchTools(source, pages ?: return null, log)
    }
}
