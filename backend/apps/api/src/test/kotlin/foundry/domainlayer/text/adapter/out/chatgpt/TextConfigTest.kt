package foundry.domainlayer.text.adapter.out.chatgpt

import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.domainlayer.connection.adapter.out.chatgpt.Endpoints
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.application.service.ChatGptAccess
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.domainlayer.text.adapter.out.fake.FakeText
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextMessage
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.TextRole
import foundry.support.FakeAuthServer
import foundry.support.FakeConnectionStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.io.ClassPathResource
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** 글 공급사는 설정으로만 정해지고, 모르는 값이나 모델 이름이 없는 chatgpt 는 기동에 실패한다. */
class TextConfigTest {
    /** 개발자의 backend/.env 가 섞이지 않도록 application.yml 의 값만 꺼내 쓴다. */
    private val yaml = YamlPropertySourceLoader()
        .load("application", ClassPathResource("application.yml"))
        .filterIsInstance<EnumerablePropertySource<*>>()
        .flatMap { source -> source.propertyNames.map { it to "${source.getProperty(it)}" } }
        .filter { (name) -> name.startsWith("foundry.text.") }

    private val endpoints = FakeAuthServer.endpoints("http://127.0.0.1:1")
    private val access = ChatGptAccess(FakeConnectionStore(), CredentialFile { Path.of("/unused") }, OAuthClient(endpoints))

    private val api = ApplicationContextRunner()
        .withUserConfiguration(TextConfig::class.java)
        .withBean(Endpoints::class.java, { endpoints })
        .withBean(ChatGptAccess::class.java, { access })
        .withPropertyValues("spring.profiles.active=api", *yaml.map { (name, value) -> "$name=$value" }.toTypedArray())

    @Test
    fun `fake is the default and never leaves the process`() = api.run {
        assertEquals(FakeText::class, it.getBean(TextPort::class.java)::class)
    }

    @Test
    fun `chatgpt needs a model name`() {
        api.withPropertyValues("TEXT_PROVIDER=chatgpt", "CHATGPT_MODEL=gpt-test-1").run {
            val port = it.getBean(TextPort::class.java)
            assertEquals(ChatGptText::class, port::class)
            assertEquals("gpt-test-1", port.model)
        }
        listOf("", "-starts-with-a-dash", "has space", "a".repeat(65)).forEach { model ->
            api.withPropertyValues("TEXT_PROVIDER=chatgpt", "CHATGPT_MODEL=$model").run {
                val messages = generateSequence(it.startupFailure) { e -> e.cause }.map { e -> e.message.orEmpty() }.toList()
                assertTrue(messages.any { message -> "CHATGPT_MODEL" in message }, "'$model' $messages")
            }
        }
    }

    @Test
    fun `reasoning settings are independent`() {
        val chatGpt = api.withPropertyValues("TEXT_PROVIDER=chatgpt", "CHATGPT_MODEL=gpt-test-1")
        chatGpt.withPropertyValues("CHATGPT_REASONING_MODE=pro").run {
            assertEquals(mapOf("mode" to "pro"), it.getBean(TextSettings::class.java).reasoning())
        }
        for (effort in listOf("low", "medium", "high", "xhigh", "max")) {
            chatGpt.withPropertyValues("CHATGPT_REASONING_EFFORT=$effort").run {
                assertEquals(mapOf("effort" to effort), it.getBean(TextSettings::class.java).reasoning())
            }
        }
        chatGpt.withPropertyValues("CHATGPT_REASONING_MODE= ", "CHATGPT_REASONING_EFFORT=").run {
            assertTrue(it.getBean(TextSettings::class.java).reasoning().isEmpty())
        }
    }

    @Test
    fun `unknown reasoning settings stop startup without revealing their values`() {
        for (setting in listOf("CHATGPT_REASONING_MODE", "CHATGPT_REASONING_EFFORT")) {
            api.withPropertyValues("$setting=setting-canary").run {
                val messages = generateSequence(it.startupFailure) { e -> e.cause }.map { e -> e.message.orEmpty() }.toList()
                assertTrue(messages.any { message -> setting in message })
                assertFalse(messages.any { message -> "setting-canary" in message })
            }
        }
    }

    @Test
    fun `unknown provider stops startup`() {
        assertEquals("\${TEXT_PROVIDER:fake}", yaml.toMap()["foundry.text.provider"])
        listOf("", "openai", "none").forEach { provider ->
            api.withPropertyValues("TEXT_PROVIDER=$provider").run { assertNotNull(it.startupFailure, "'$provider'") }
        }
    }

    @Test
    fun `other roles have no text provider`() = api.withPropertyValues("spring.profiles.active=worker").run {
        assertFalse(it.containsBean("textPort"))
    }

    @Test
    fun `fake answer depends only on the request and says it is fake`() {
        val messages = listOf(
            TextMessage(TextRole.USER, "질문"), TextMessage(TextRole.ASSISTANT, "답"), TextMessage(TextRole.USER, "새 질문"),
        )
        fun answer() = FakeText(Duration.ZERO)
            .start(TextRequest(UUID.randomUUID(), UsePurpose.USER_REQUEST, "지시", messages))
            .use { stream -> generateSequence { stream.next(Duration.ZERO) }.toList() }

        val events = answer()
        assertEquals(TextEvent.Completed, events.last())
        val text = events.filterIsInstance<TextEvent.Delta>().joinToString("") { it.text }
        assertTrue("가짜 공급사" in text && "4자" in text && "앞 메시지: 2개" in text, text)
        assertEquals(text, answer().filterIsInstance<TextEvent.Delta>().joinToString("") { it.text })
    }
}
