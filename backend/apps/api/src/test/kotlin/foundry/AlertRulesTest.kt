package foundry

import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.adapter.out.metrics.WorkflowStateGauges
import foundry.domainlayer.job.adapter.out.persistence.WorkflowStats
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.metrics.MeteredProvider
import foundry.domainlayer.storage.adapter.out.metrics.MeteredObjectStorage
import foundry.domainlayer.storage.adapter.out.s3.DisabledObjectStorage
import foundry.global.metrics.CallTarget
import foundry.global.metrics.ExternalCallMetrics
import foundry.global.metrics.MetricsSettings
import foundry.support.Contracts
import foundry.support.RecordingHandler
import foundry.support.Series
import foundry.support.parseScrape
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.dataformat.yaml.YAMLMapper
import java.time.Duration

/** 경고 규칙이 실제로 내는 이름과 라벨만 쓰는지 본다. 이름이 어긋난 규칙은 오류 없이 영영 울리지 않는다. */
class AlertRulesTest {
    private val rules: List<JsonNode> = YAMLMapper.builder().build()
        .readTree(Contracts.dir.resolve("prometheus/content-foundry.rules.yml"))["groups"].values().flatMap { it["rules"].values() }

    /** 앱이 등록하는 모든 `foundry_*` series. */
    private val scraped: List<Series> = PrometheusMeterRegistry(PrometheusConfig.DEFAULT).run {
        JobMetrics(this).run {
            accepting { AcceptResult.Duplicate }
            running(RecordingHandler())
            heartbeating { true }
            completing { true }
            failing { _, _ -> null }
            retrying { emptyList() }
            reclaiming { emptyList() }
            deadLettering("discovery-v1") { _, _, _ -> }
            publishing { _, _ -> emptySet() }
        }
        val calls = ExternalCallMetrics(this)
        MeteredProvider(FakeProvider(), CallTarget.PROVIDER_FAKE, calls)
        MeteredObjectStorage(DisabledObjectStorage, calls)
        val settings = MetricsSettings(null, "127.0.0.1", listOf("localhost"), Duration.ofSeconds(15))
        WorkflowStateGauges(settings, this, { WorkflowStats(emptyList(), 0, 0.0) })
        parseScrape(scrape())
    }

    @Test
    fun `every rule has a unique name, a severity and a summary`() {
        val names = rules.map { it["alert"].asString() }
        assertEquals(14, names.toSet().size)
        assertEquals(names.size, names.toSet().size)
        rules.forEach { rule ->
            val name = rule["alert"].asString()
            assertTrue(rule.at("/labels/severity").asString() in setOf("warning", "critical"), name)
            assertEquals("content-foundry", rule.at("/labels/service").asString(), name)
            assertTrue(rule.at("/annotations/summary").asString().isNotBlank(), name)
            assertTrue(Regex("\\d+m").matches(rule["for"].asString()), name)
        }
    }

    @Test
    fun `rules only read metrics that the app reports`() = rules.forEach { rule ->
        val expression = rule["expr"].asString()
        // 라벨과 기간을 지우고 남은 이름은 PromQL 의 함수이거나 앱이 내는 지표다
        val names = NAME.findAll(expression.replace(Regex("""\{[^}]*}|\[[^]]*]|(by|without) \([^)]*\)"""), " ")).map { it.value }.toSet() - FUNCTIONS
        assertTrue(names.isNotEmpty(), expression)
        names.forEach { name -> assertTrue(scraped.any { it.name == name }, "${rule["alert"].asString()}: $name") }
    }

    @Test
    fun `rules only select labels that the metric has`() = rules.forEach { rule ->
        val expression = rule["expr"].asString()
        val name = rule["alert"].asString()
        SELECTOR.findAll(expression).forEach { (_, metric, labels) ->
            assertEquals("", labels.replace(MATCHER, "").replace(",", "").trim(), "$name: 읽지 못한 조건")
            MATCHER.findAll(labels).forEach { (_, key, values) ->
                values.split('|').forEach { value ->
                    assertTrue(scraped.any { it.name == metric && it.labels[key] == value }, "$name: $metric{$key=$value}")
                }
            }
        }
        val grouped = GROUPING.findAll(expression).flatMap { it.groupValues[1].split(',') }.map { it.trim() }.toSet()
        val used = scraped.filter { it.name in NAME.findAll(expression).map { match -> match.value } }
        grouped.forEach { key -> assertTrue(used.all { key in it.labels }, "$name: by ($key)") }
    }

    private operator fun MatchResult.component1() = value
    private operator fun MatchResult.component2() = groupValues[1]
    private operator fun MatchResult.component3() = groupValues[2]

    private companion object {
        val NAME = Regex("[a-zA-Z_:][a-zA-Z0-9_:]*")
        val SELECTOR = Regex("""([a-z_]+)\{([^}]*)}""")
        val MATCHER = Regex("""([a-z_]+)(?:=~|!~|!=|=)"([^"]*)"""")
        val GROUPING = Regex("""by \(([^)]*)\)""")
        val FUNCTIONS = setOf("time", "max", "sum", "rate", "increase", "absent", "max_over_time")
    }
}
