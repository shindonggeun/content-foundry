package foundry.support

import foundry.adapter.metrics.MetricsServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.context.ConfigurableApplicationContext

/** scrape 본문의 한 줄. */
class Series(val name: String, val labels: Map<String, String>, val value: Double)

private val LINE = Regex("""([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\{(.*)})? (\S+)""")
private val LABEL = Regex("""([a-zA-Z_][a-zA-Z0-9_]*)="((?:[^"\\]|\\.)*)"""")

fun parseScrape(body: String): List<Series> = body.lines().filter { it.isNotEmpty() && !it.startsWith("#") }.map { line ->
    val (name, labels, value) = checkNotNull(LINE.matchEntire(line)) { line }.destructured
    Series(name, LABEL.findAll(labels).associate { it.groupValues[1] to it.groupValues[2] }, value.toDouble())
}

/** 앱이 연 지표 포트를 실제로 읽는다. */
fun ConfigurableApplicationContext.scrape(): String {
    val port = checkNotNull(getBean(MetricsServer::class.java).port) { "지표 포트가 꺼져 있습니다" }
    return request(port, "GET", "/metrics").also { assertEquals(200, it.statusCode(), it.body()) }.body()
}

/** 이름과 [labels] 가 맞는 하나의 값. */
fun List<Series>.value(name: String, vararg labels: Pair<String, String>): Double =
    single { it.name == name && it.labels == labels.toMap() }.value
