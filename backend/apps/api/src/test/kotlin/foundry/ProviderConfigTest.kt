package foundry

import foundry.adapter.provider.FakeProvider
import foundry.adapter.provider.ProviderConfig
import foundry.adapter.provider.ProviderMode
import foundry.application.provider.ProviderPort
import foundry.domainlayer.provider.adapter.out.metrics.MeteredProvider
import foundry.global.metrics.ExternalCallMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.io.ClassPathResource

/** 공급사 설정이 없거나 모르는 값이면 다른 공급사로 넘어가지 않고 기동에 실패한다. */
class ProviderConfigTest {
    /** 개발자의 backend/.env 가 섞이지 않도록 application.yml 의 값만 꺼내 쓴다. */
    private val modeInYaml = YamlPropertySourceLoader()
        .load("application", ClassPathResource("application.yml"))
        .filterIsInstance<EnumerablePropertySource<*>>()
        .mapNotNull { it.getProperty("foundry.provider.mode") }
        .single().toString()

    private val worker = ApplicationContextRunner()
        .withUserConfiguration(ProviderConfig::class.java)
        .withBean(ExternalCallMetrics::class.java, { ExternalCallMetrics(SimpleMeterRegistry()) })
        .withPropertyValues("spring.profiles.active=worker", "foundry.provider.mode=$modeInYaml")

    @Test
    fun `fake is the only mode`() {
        assertEquals(listOf(ProviderMode.FAKE), ProviderMode.entries)
        worker.withPropertyValues("PROVIDER_MODE=fake").run {
            assertEquals(FakeProvider::class, (it.getBean(ProviderPort::class.java) as MeteredProvider).provider::class)
        }
    }

    @Test
    fun `missing or unknown mode stops startup`() {
        assertEquals("\${PROVIDER_MODE}", modeInYaml)
        worker.run { assertNotNull(it.startupFailure, "없음") }
        listOf("", "openai", "none").forEach { mode ->
            worker.withPropertyValues("PROVIDER_MODE=$mode").run { assertNotNull(it.startupFailure, "'$mode'") }
        }
    }
}
