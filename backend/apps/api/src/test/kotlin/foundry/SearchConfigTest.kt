package foundry

import foundry.domainlayer.conversation.adapter.out.settings.AnswerConfig
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.application.service.AnswerStreamer
import foundry.domainlayer.search.adapter.out.fake.FakePages
import foundry.domainlayer.search.adapter.out.fake.FakeSearch
import foundry.domainlayer.search.adapter.out.http.PageFetcher
import foundry.domainlayer.search.adapter.out.http.SearchConfig
import foundry.domainlayer.search.adapter.out.http.SearxngSearch
import foundry.domainlayer.search.adapter.out.http.webGet
import foundry.domainlayer.search.application.port.out.PagePort
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.application.port.out.SearchPort
import foundry.domainlayer.search.application.service.SearchTools
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.SearchOutcome
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.SearchQuery
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.domain.model.LimitKind
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.support.MemoryConversationStore
import foundry.support.MemorySearchLog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.io.ClassPathResource
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.net.URI
import java.time.Duration

/** 검색과 읽기는 설정으로만 정해지고, 모르는 값이나 주소가 없는 searxng 는 기동에 실패한다. */
@ExtendWith(OutputCaptureExtension::class)
class SearchConfigTest {
    private class NamedText(override val provider: TextProvider) : TextPort {
        override val model = "test"

        override fun start(request: TextRequest) = error("부르지 않는다")
    }

    /** 개발자의 backend/.env 가 섞이지 않도록 application.yml 의 값만 꺼내 쓴다. */
    private val yaml = YamlPropertySourceLoader()
        .load("application", ClassPathResource("application.yml"))
        .filterIsInstance<EnumerablePropertySource<*>>()
        .flatMap { source -> source.propertyNames.map { "$it=${source.getProperty(it)}" } }
        .filter { it.startsWith("foundry.search.") }

    @Test
    fun `fake is the default and never leaves the process`() {
        api().run {
            val search = it.getBean(SearchPort::class.java)
            val pages = it.getBean(PagePort::class.java)
            assertEquals(SearchProvider.FAKE to PageProvider.FAKE, search.provider to pages.provider)

            fun find(query: String) = search.search(SearchQuery.parse(query)!!)
            val found = find("바다") as SearchOutcome.Found
            assertEquals(listOf("fake.example.test"), found.results.map { result -> result.url.host }.distinct())
            assertEquals(0, (find("결과 없음") as SearchOutcome.Found).results.size)
            assertEquals(ToolFailure.SEARCH_UNAVAILABLE, (find("검색 실패") as SearchOutcome.Failed).reason)
            val page = pages.read(found.results.first().url) as PageOutcome.Read
            assertTrue("가짜 원문" in page.page.text)
        }
    }

    @Test
    fun `off has neither`() {
        api().withPropertyValues("SEARCH_PROVIDER=off").run { assertNoTools(it) }
    }

    @Test
    fun `fake results are not given to a real model`(output: CapturedOutput) {
        api(TextProvider.CHATGPT).run { assertNoTools(it) }
        assertEquals(1, output.all.lines().count { "SEARCH_PROVIDER" in it && "WARN" in it }, output.all)
    }

    @ParameterizedTest
    @ValueSource(strings = ["http://searxng:8080", "http://127.0.0.1:8080/", "https://search.example.test"])
    fun `searxng reads real pages`(url: String) = TextProvider.entries.forEach { provider ->
        api(provider).withPropertyValues("SEARCH_PROVIDER=searxng", "SEARXNG_URL=$url").run {
            assertEquals(SearchProvider.SEARXNG, it.getBean(SearchPort::class.java).provider)
            assertEquals(PageProvider.HTTP, it.getBean(PagePort::class.java).provider)
            assertNotNull(it.getBean(SearchTools::class.java))
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "searxng:8080", "ftp://searxng", "http://", "http://canary@searxng", "http://searxng/search", "http://searxng?q=1",
            "http://searxng/#x", "http://searxng:0", "http://searxng:70000", "http://sear xng",
        ],
    )
    fun `searxng needs a plain base address`(url: String) {
        api().withPropertyValues("SEARCH_PROVIDER=searxng", "SEARXNG_URL=$url").run {
            val messages = generateSequence(it.startupFailure) { e -> e.cause }.map { e -> e.message.orEmpty() }.toList()
            assertTrue(messages.any { message -> "SEARXNG_URL" in message }, "'$url' $messages")
            assertFalse(messages.any { message -> "canary" in message }, "값을 적지 않는다")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "google", "none"])
    fun `unknown provider stops startup`(provider: String) {
        api().withPropertyValues("SEARCH_PROVIDER=$provider").run { assertNotNull(it.startupFailure) }
    }

    /** 20초까지 걸리는 동안 DB 연결을 잡고 있지 않게 한다. */
    @Test
    fun `no search or read starts inside a transaction`() {
        val query = SearchQuery.parse("바다")!!
        val url = WebUrl.parse("https://example.com/")!!
        TransactionSynchronizationManager.setActualTransactionActive(true)
        try {
            listOf(FakeSearch(), SearxngSearch(URI("http://127.0.0.1:1"))).forEach { assertThrows<IllegalStateException> { it.search(query) } }
            listOf(FakePages(), PageFetcher(webGet())).forEach { assertThrows<IllegalStateException> { it.read(url) } }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }
    }

    @Test
    fun `other roles have neither`() {
        api().withPropertyValues("spring.profiles.active=worker").run {
            assertFalse(it.containsBean("searchPort") || it.containsBean("pagePort") || it.containsBean("searchTools"))
            assertFalse(it.containsBean("answerStreamer"))
        }
    }

    private val noLimits = object : TextLimitStore {
        override fun remainingPause(provider: TextProvider): Duration? = null

        override fun pause(provider: TextProvider, kind: LimitKind, duration: Duration) = Unit
    }

    /** 도구가 꺼져도 답변은 그대로 돈다. [AnswerStreamer] 도 함께 띄워 도구 없이 만들어지는지 본다. */
    private fun api(text: TextProvider = TextProvider.FAKE) = ApplicationContextRunner()
        .withUserConfiguration(SearchConfig::class.java, AnswerConfig::class.java)
        .withBean(TextPort::class.java, { NamedText(text) })
        .withBean(SearchLog::class.java, { MemorySearchLog() })
        .withBean(ConversationStore::class.java, { MemoryConversationStore() })
        .withBean(TextLimitStore::class.java, { noLimits })
        .withPropertyValues("spring.profiles.active=api", *yaml.toTypedArray())

    private fun assertNoTools(context: AssertableApplicationContext) {
        assertEquals(null, context.startupFailure)
        assertEquals(null, context.getBeanProvider(SearchPort::class.java).ifAvailable)
        assertEquals(null, context.getBeanProvider(PagePort::class.java).ifAvailable)
        assertEquals(null, context.getBeanProvider(SearchTools::class.java).ifAvailable)
        assertNotNull(context.getBean(AnswerStreamer::class.java))
    }
}
