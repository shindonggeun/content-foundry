package foundry.support

import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.periodAt
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import org.awaitility.Awaitility.await
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 서울의 2026-12-15 정오. 예산은 시각을 인자로 받으므로 테스트가 정한다. */
val BUDGET_NOW: Instant = Instant.parse("2026-12-15T03:00:00Z")

/**
 * 예산 테스트의 공급사 계정과 현금이 들지 않는 이미지 가격. 앱에는 이런 행을 만드는 길이 아직 없다.
 * 지울 수 없는 테이블이라 행이 남는다. 계정마다 모델 이름을 새로 써서 가격이 섞이지 않게 한다. [model] 을 정한 계정끼리는
 * 처음 넣은 가격을 나눠 쓴다.
 */
class TestAccount(
    private val jdbc: JdbcClient,
    val sourceMode: SourceMode = SourceMode.MOCK,
    enabled: Boolean = true,
    private val provider: String = "FAKE",
    model: String? = null,
) {
    val id: UUID = UUID.randomUUID()
    val model = model ?: "model-$id"
    private val lockAccount = "SELECT 1 FROM provider_accounts WHERE id = '$id' FOR NO KEY UPDATE"

    init {
        jdbc.sql("INSERT INTO provider_accounts (id, provider, label, source_mode, enabled) VALUES (?, ?, ?, ?, ?)")
            .params(id, provider, "$id", sourceMode.name, enabled).update()
        price(UsageUnit.IMAGES)
    }

    fun price(unit: UsageUnit, cash: Boolean = false, capability: Capability = Capability.IMAGE) {
        jdbc.sql(
            """
            INSERT INTO provider_price_versions
                (id, provider, model, capability, unit, cash_free, price_per_unit, currency, effective_at, checked_at)
            VALUES (?, ?, ?, ?, ?, ?, CASE WHEN ? THEN 0.04 END, CASE WHEN ? THEN 'USD' END, 'epoch', 'epoch')
            ON CONFLICT (provider, model, capability, unit, effective_at) DO NOTHING
            """,
        ).params(UUID.randomUUID(), provider, model, capability.name, unit.name, !cash, cash, cash).update()
    }

    /** [at] 이 속한 기간의 한도. NONE 은 그 달로 끝난다. */
    fun pool(
        limit: String, period: PeriodUnit = PeriodUnit.MONTH, unit: UsageUnit = UsageUnit.IMAGES,
        zone: String = "Asia/Seoul", at: Instant = BUDGET_NOW,
    ): UUID {
        val pool = UUID.randomUUID()
        val rule = if (period == PeriodUnit.NONE) PeriodUnit.MONTH else period
        val current = checkNotNull(periodAt(rule, 1, ZoneId.of(zone), at))
        jdbc.sql(
            """
            INSERT INTO quota_pools
                (id, account_id, pool_kind, unit, period_key, starts_at, ends_at, period_unit, reset_timezone, app_limit,
                 created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            pool, id, "PER_$period", unit.name, current.key, current.startsAt.atOffset(ZoneOffset.UTC),
            current.endsAt.atOffset(ZoneOffset.UTC), period.name, zone, BigDecimal(limit),
            BUDGET_NOW.atOffset(ZoneOffset.UTC),
        ).update()
        return pool
    }

    /** 접수는 켜진 계정이 하나일 때만 받는다. 다른 시험이 남긴 같은 공급사와 방식의 계정을 끈다. */
    fun leaveAlone() {
        jdbc.sql("UPDATE provider_accounts SET enabled = false WHERE provider = ? AND source_mode = ? AND id <> ?")
            .params(provider, sourceMode.name, id).update()
    }

    /** [period] 로 이어지는 한도의 기간. 이른 것부터다. */
    fun periods(period: PeriodUnit): List<UUID> =
        jdbc.sql("SELECT id FROM quota_pools WHERE account_id = ? AND period_unit = ? ORDER BY starts_at")
            .params(id, period.name).query { rs, _ -> rs.getObject(1, UUID::class.java) }.list()

    /** 이 계정이 낸 요청의 상태. 만든 순서다. */
    fun states(): List<String> = jdbc.sql("SELECT state FROM provider_requests WHERE account_id = ? ORDER BY created_at")
        .param(id).query { rs, _ -> rs.getString(1) }.list()

    /**
     * 커밋하지 않은 [holding] 이 잡은 행을 [action] 이 [count] 개 모두 기다릴 때 커밋해 한꺼번에 겹치게 한다.
     * 연결 풀이 4개라 [count] 는 3 까지다. 더 많으면 잠금이 아니라 연결을 기다린다.
     */
    fun <T> race(count: Int, holding: String = lockAccount, action: (Int) -> T): List<T> =
        Executors.newFixedThreadPool(count).use { pool ->
            val started = TestPostgres.connect().use { holder ->
                holder.autoCommit = false
                holder.createStatement().use { statement ->
                    statement.execute(holding)
                    val started = List(count) { index -> pool.submit(Callable { action(index) }) }
                    // 뒤에 온 것은 이 연결이 아니라 앞서 기다리는 것의 잠금을 기다리므로 막은 연결로 거르지 않는다
                    await().atMost(Duration.ofSeconds(9)).until {
                        statement.executeQuery("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted")
                            .use { it.next() && it.getInt(1) == count }
                    }
                    holder.commit()
                    started
                }
            }
            started.map { it.get(20, TimeUnit.SECONDS) }
        }
}

/** 한도의 원장 합. `예약/사용` 이다. */
fun JdbcClient.poolUsage(pool: UUID): String =
    sql(
        """
        SELECT trim_scale(COALESCE(SUM(delta_reserved), 0)) || '/' || trim_scale(COALESCE(SUM(delta_settled), 0))
        FROM budget_ledger WHERE pool_id = ?
        """,
    ).param(pool).query(String::class.java).single()
