package foundry.domainlayer.budget.adapter.out.metrics

import foundry.domainlayer.budget.application.service.OBSERVATION_TTL
import foundry.domainlayer.budget.application.service.OBSERVED_MODES
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.metrics.MetricsSettings
import foundry.global.metrics.StateProbe
import foundry.global.metrics.label
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** 계정 이름과 임의의 공급사·한도 코드는 노출하지 않는다. 같은 라벨은 합치되 경고에는 개별 한도의 최댓값을 쓴다. */
private enum class Provider { FAKE, OPENAI, GOOGLE, ELEVENLABS, YOUTUBE, OTHER }
private enum class Pool { PER_DAY, PER_MONTH, PER_NONE, OTHER }

private data class Key(val provider: Provider, val pool: Pool, val unit: UsageUnit)
private class Usage(val used: Double, val limit: Double, val age: Double?, val needsObservation: Boolean) {
    val stale get() = needsObservation && (age == null || age > OBSERVATION_TTL.seconds)
}

private class Snapshot(val pools: Map<Key, List<Usage>>, val open: Map<Provider, Long>, val expires: Instant)

@Component
@Profile("orchestrator")
class BudgetGauges(
    private val jdbc: JdbcClient,
    private val registry: MeterRegistry,
    private val settings: MetricsSettings,
    private val clock: Clock = Clock.systemUTC(),
) : StateProbe {
    private val failures = registry.counter("foundry.budget.sample.failures")
    private val registered = mutableSetOf<Key>()

    @Volatile
    private var snapshot: Snapshot? = null

    init {
        Provider.entries.forEach { provider ->
            Gauge.builder("foundry.provider.requests.unresolved") {
                current()?.open?.getOrDefault(provider, 0L)?.toDouble() ?: Double.NaN
            }.tag("provider", provider.label).register(registry)
        }
    }

    private fun current() = snapshot?.takeIf { clock.instant() <= it.expires }

    override fun sample() {
        try {
            val now = clock.instant()
            val pools = jdbc.sql(POOLS).param("now", now.atOffset(ZoneOffset.UTC)).query { row, _ ->
                val provider = provider(row.getString("provider"))
                val pool = Pool.entries.find { it.name == row.getString("pool_kind") } ?: Pool.OTHER
                val key = Key(provider, pool, UsageUnit.valueOf(row.getString("unit")))
                val age = row.getDouble("age").takeUnless { row.wasNull() }
                val needsObservation = row.getBoolean("active") && SourceMode.valueOf(row.getString("source_mode")) in OBSERVED_MODES
                key to Usage(row.getDouble("used"), row.getDouble("app_limit"), age, needsObservation)
            }.list().groupBy({ it.first }, { it.second })
            val open = jdbc.sql(OPEN).query { row, _ ->
                provider(row.getString("provider")) to row.getLong("requests")
            }.list().groupingBy { it.first }.fold(0L) { sum, pair -> sum + pair.second }
            pools.keys.filterNot(registered::contains).forEach { key ->
                register(key)
                registered.add(key)
            }
            snapshot = Snapshot(pools, open, now.plus(settings.stateInterval.multipliedBy(3)))
        } catch (failure: Throwable) {
            snapshot = null
            failures.increment()
            throw failure
        }
    }

    private fun register(key: Key) {
        fun gauge(name: String, unit: String? = null, value: (List<Usage>) -> Double?) {
            Gauge.builder(name) { current()?.pools?.get(key)?.let(value) ?: Double.NaN }
                .tags("provider", key.provider.label, "pool", key.pool.label, "unit", key.unit.label)
                .baseUnit(unit).register(registry)
        }
        gauge("foundry.quota.used") { it.sumOf(Usage::used) }
        gauge("foundry.quota.limit") { it.sumOf(Usage::limit) }
        gauge("foundry.quota.max.ratio") { rows -> rows.filter { it.limit > 0 }.maxOfOrNull { it.used / it.limit } }
        gauge("foundry.quota.observation.age", "seconds") { rows ->
            val required = rows.filter(Usage::needsObservation)
            if (required.any { it.age == null }) null else required.maxOfOrNull { checkNotNull(it.age) }
        }
        gauge("foundry.quota.observation.stale") { rows -> rows.count(Usage::stale).toDouble() }
    }

    private fun provider(code: String) = Provider.entries.find { it.name == code } ?: Provider.OTHER

    private companion object {
        const val POOLS = """
            SELECT a.provider, p.pool_kind, p.unit, p.app_limit,
                a.source_mode, (a.enabled AND p.blocked_reason IS NULL) AS active,
                EXTRACT(EPOCH FROM CAST(:now AS timestamptz) -
                    (SELECT max(observed_at) FROM quota_observations WHERE pool_id = p.id)) AS age,
                (SELECT COALESCE(sum(delta_reserved + delta_settled), 0) FROM budget_ledger WHERE pool_id = p.id) AS used
            FROM quota_pools p JOIN provider_accounts a ON a.id = p.account_id
            WHERE p.starts_at <= :now AND :now < p.ends_at
        """
        const val OPEN = """
            SELECT a.provider, count(*) AS requests
            FROM provider_requests r JOIN provider_accounts a ON a.id = r.account_id
            WHERE r.state IN ('RESERVED', 'SUBMITTED', 'UNKNOWN') GROUP BY a.provider
        """
    }
}
