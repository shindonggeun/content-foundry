package foundry.domainlayer.budget.adapter.out.persistence

import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.domain.model.BlockReason
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.CashTotal
import foundry.domainlayer.budget.domain.model.Period
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.PoolUsage
import foundry.domainlayer.budget.domain.model.ProviderAccount
import foundry.domainlayer.budget.domain.model.ProviderPrice
import foundry.domainlayer.budget.domain.model.QuotaObservation
import foundry.domainlayer.budget.domain.model.QuotaPool
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val ACCOUNT_COLUMNS = "id, provider, label, source_mode, enabled"

private const val PRICE_COLUMNS =
    "id, provider, model, capability, unit, price_per_unit, currency, effective_at, checked_at, source_url"

private const val POOL_COLUMNS =
    "p.id, p.account_id, p.pool_kind, p.unit, p.period_key, p.starts_at, p.ends_at, p.period_unit, p.anchor_day, " +
        "p.reset_timezone, p.app_limit, p.blocked_reason, p.alerted_percent, p.version"

private const val REQUEST_COLUMNS =
    "id, request_key, job_id, account_id, model, capability, unit, estimated_max, input_hash, state, external_id, " +
        "actual, cash_amount, cash_currency, created_at"

private const val OBSERVATION_COLUMNS = "id, pool_id, provider_remaining, observed_at, settled_watermark"

/** `p` 와 `q` 가 같은 한도의 기간이다. */
private const val SAME_LIMIT = "p.account_id = q.account_id AND p.pool_kind = q.pool_kind AND p.unit = q.unit"

/** 닫히지 않은 요청. `provider_requests_open_idx` 의 조건과 같은 글이라 그 인덱스를 쓴다. 파라미터로 넘기면 쓰지 못한다. */
private const val OPEN_STATES = "('RESERVED', 'SUBMITTED', 'UNKNOWN')"

/** `provider_accounts` 부터 `budget_ledger` 까지 V18 의 테이블 */
@Repository
class JdbcBudgetStore(private val jdbc: JdbcClient) : BudgetStore {
    /** 계정을 FK 로 가리키는 행의 INSERT 는 막지 않는다. */
    override fun lockAccount(accountId: UUID): ProviderAccount? = jdbc
        .sql("SELECT $ACCOUNT_COLUMNS FROM provider_accounts WHERE id = :accountId FOR NO KEY UPDATE")
        .param("accountId", accountId)
        .query { rs, _ -> rs.toAccount() }
        .optional().getOrNull()

    override fun findPrice(
        provider: String, model: String, capability: Capability, unit: UsageUnit, at: Instant,
    ): ProviderPrice? = jdbc
        .sql(
            """
            SELECT $PRICE_COLUMNS FROM provider_price_versions
            WHERE provider = :provider AND model = :model AND capability = :capability AND unit = :unit
              AND effective_at <= :at
            ORDER BY effective_at DESC LIMIT 1
            """,
        )
        .param("provider", provider)
        .param("model", model)
        .param("capability", capability.name)
        .param("unit", unit.name)
        .param("at", at.atOffset(ZoneOffset.UTC))
        .query { rs, _ -> rs.toPrice() }
        .optional().getOrNull()

    override fun findPools(accountId: UUID, unit: UsageUnit, at: Instant): List<QuotaPool> = jdbc
        .sql(
            """
            SELECT DISTINCT ON (p.pool_kind) $POOL_COLUMNS FROM quota_pools p
            WHERE p.account_id = :accountId AND p.unit = :unit
            ORDER BY p.pool_kind, (p.starts_at <= :at) DESC, p.starts_at DESC
            """,
        )
        .param("accountId", accountId)
        .param("unit", unit.name)
        .param("at", at.atOffset(ZoneOffset.UTC))
        .query { rs, _ -> rs.toPool() }
        .list()

    override fun findPool(poolId: UUID): QuotaPool? = jdbc
        .sql("SELECT $POOL_COLUMNS FROM quota_pools p WHERE p.id = :poolId")
        .param("poolId", poolId)
        .query { rs, _ -> rs.toPool() }
        .optional().getOrNull()

    override fun insertNextPeriod(previous: QuotaPool, period: Period, at: Instant): QuotaPool = jdbc
        .sql(
            """
            INSERT INTO quota_pools AS p
                (id, account_id, pool_kind, unit, period_key, starts_at, ends_at, period_unit, anchor_day, reset_timezone,
                 app_limit, blocked_reason, created_at)
            SELECT :id, q.account_id, q.pool_kind, q.unit, :periodKey, :startsAt, :endsAt, q.period_unit, q.anchor_day,
                q.reset_timezone, q.app_limit, q.blocked_reason, :at
            FROM quota_pools q WHERE q.id = :previousId
            RETURNING $POOL_COLUMNS
            """,
        )
        .param("id", UUID.randomUUID())
        .param("periodKey", period.key)
        .param("startsAt", period.startsAt.atOffset(ZoneOffset.UTC))
        .param("endsAt", period.endsAt.atOffset(ZoneOffset.UTC))
        .param("at", at.atOffset(ZoneOffset.UTC))
        .param("previousId", previous.id)
        .query { rs, _ -> rs.toPool() }
        .single()

    override fun hasLaterPeriod(poolId: UUID): Boolean = jdbc
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM quota_pools q JOIN quota_pools p ON $SAME_LIMIT AND p.starts_at > q.starts_at
                WHERE q.id = :poolId)
            """,
        )
        .param("poolId", poolId)
        .query { rs, _ -> rs.getBoolean(1) }
        .single()

    override fun usage(poolId: UUID): PoolUsage = jdbc
        .sql(
            """
            SELECT COALESCE(SUM(delta_reserved), 0) AS reserved, COALESCE(SUM(delta_settled), 0) AS settled
            FROM budget_ledger WHERE pool_id = :poolId
            """,
        )
        .param("poolId", poolId)
        .query { rs, _ -> PoolUsage(rs.getBigDecimal("reserved"), rs.getBigDecimal("settled")) }
        .single()

    override fun updatePolicy(poolId: UUID, appLimit: BigDecimal, blockedReason: BlockReason?): QuotaPool = jdbc
        .sql(
            """
            UPDATE quota_pools AS p SET app_limit = :appLimit, blocked_reason = :reason, version = p.version + 1,
                alerted_percent = CASE WHEN p.app_limit = :appLimit THEN p.alerted_percent ELSE 0 END
            WHERE p.id = :poolId
            RETURNING $POOL_COLUMNS
            """,
        )
        .param("appLimit", appLimit)
        .param("reason", blockedReason?.name)
        .param("poolId", poolId)
        .query { rs, _ -> rs.toPool() }
        .single()

    override fun raiseAlert(poolId: UUID, percent: Int) {
        jdbc.sql("UPDATE quota_pools SET alerted_percent = :percent WHERE id = :poolId")
            .param("percent", percent)
            .param("poolId", poolId)
            .update()
    }

    /** 이미 막힌 한도도 버전을 올린다. 앞의 차단만 보고 푸는 요청이 지게 한다. */
    override fun blockPools(requestId: UUID, reason: BlockReason) {
        jdbc.sql(
            """
            UPDATE quota_pools AS p SET blocked_reason = :reason, version = p.version + 1
            FROM budget_reservations r JOIN quota_pools q ON q.id = r.pool_id
            WHERE r.request_id = :requestId AND $SAME_LIMIT AND p.starts_at >= q.starts_at
            """,
        )
            .param("reason", reason.name)
            .param("requestId", requestId)
            .update()
    }

    override fun findLatestObservation(poolId: UUID): QuotaObservation? = jdbc
        .sql("SELECT $OBSERVATION_COLUMNS FROM quota_observations WHERE pool_id = :poolId ORDER BY observed_at DESC LIMIT 1")
        .param("poolId", poolId)
        .query { rs, _ -> rs.toObservation() }
        .optional().getOrNull()

    override fun insertObservation(
        poolId: UUID, remaining: BigDecimal, observedAt: Instant, at: Instant,
    ): QuotaObservation = jdbc
        .sql(
            """
            INSERT INTO quota_observations
                (id, pool_id, provider_remaining, observed_at, settled_watermark, recorded_at)
            SELECT :id, :poolId, :remaining, :observedAt, COALESCE(SUM(delta_settled), 0), :at
            FROM budget_ledger WHERE pool_id = :poolId AND created_at <= :observedAt
            RETURNING $OBSERVATION_COLUMNS
            """,
        )
        .param("id", UUID.randomUUID())
        .param("poolId", poolId)
        .param("remaining", remaining)
        .param("observedAt", observedAt.atOffset(ZoneOffset.UTC))
        .param("at", at.atOffset(ZoneOffset.UTC))
        .query { rs, _ -> rs.toObservation() }
        .single()

    override fun accountOf(requestId: UUID): UUID? = jdbc
        .sql("SELECT account_id FROM provider_requests WHERE id = :requestId")
        .param("requestId", requestId)
        .query { rs, _ -> rs.uuid("account_id") }
        .optional().getOrNull()

    override fun lockRequest(requestId: UUID): BudgetRequest? = lockRequest("id = :value", requestId)

    override fun lockRequestByKey(requestKey: String): BudgetRequest? = lockRequest("request_key = :value", requestKey)

    override fun lockLastRequest(jobId: UUID): BudgetRequest? =
        lockRequest("job_id = :value ORDER BY closed_at IS NULL DESC, created_at DESC LIMIT 1", jobId)

    override fun findUnreleasedRequest(jobId: UUID): BudgetRequest? = jdbc
        .sql(
            """
            SELECT $REQUEST_COLUMNS FROM provider_requests WHERE job_id = :jobId AND state <> 'RELEASED'
            ORDER BY closed_at IS NULL DESC, created_at DESC LIMIT 1
            """,
        )
        .param("jobId", jobId)
        .query { rs, _ -> rs.toRequest() }
        .optional().getOrNull()

    override fun findOpenRequestOfAnotherJob(accountId: UUID, inputHash: String, jobId: UUID): UUID? = jdbc
        .sql(
            """
            SELECT id FROM provider_requests
            WHERE account_id = :accountId AND state IN $OPEN_STATES AND input_hash = :inputHash
                AND job_id IS DISTINCT FROM :jobId
            LIMIT 1
            """,
        )
        .param("accountId", accountId)
        .param("inputHash", inputHash)
        .param("jobId", jobId)
        .query { rs, _ -> rs.uuid("id") }
        .optional().getOrNull()

    override fun insertRequest(command: ReserveCommand, priceId: UUID, poolIds: List<UUID>, at: Instant): BudgetRequest {
        val request = jdbc
            .sql(
                """
                INSERT INTO provider_requests
                    (id, request_key, job_id, account_id, price_version_id, model, capability, unit, estimated_max,
                     input_hash, created_at)
                VALUES (:id, :requestKey, :jobId, :accountId, :priceId, :model, :capability, :unit, :estimatedMax,
                        :inputHash, :at)
                RETURNING $REQUEST_COLUMNS
                """,
            )
            .param("id", UUID.randomUUID())
            .param("requestKey", command.requestKey)
            .param("jobId", command.jobId)
            .param("accountId", command.accountId)
            .param("priceId", priceId)
            .param("model", command.model)
            .param("capability", command.capability.name)
            .param("unit", command.unit.name)
            .param("estimatedMax", command.estimatedMax)
            .param("inputHash", command.inputHash)
            .param("at", at.atOffset(ZoneOffset.UTC))
            .query { rs, _ -> rs.toRequest() }
            .single()
        jdbc.sql(
            """
            INSERT INTO budget_reservations (request_id, pool_id, account_id, unit, estimated_max, created_at)
            SELECT r.id, p.id, r.account_id, r.unit, r.estimated_max, r.created_at
            FROM provider_requests r, quota_pools p WHERE r.id = :requestId AND p.id IN (:poolIds)
            """,
        ).param("requestId", request.id).param("poolIds", poolIds).update()
        appendLedger(request.id, "RESERVE", BigDecimal.ZERO, at)
        return request
    }

    override fun markSubmitting(requestId: UUID, at: Instant): Boolean = jdbc
        .sql(
            """
            UPDATE provider_requests SET state = 'SUBMITTED', submit_started_at = :at
            WHERE id = :requestId AND state = 'RESERVED'
            """,
        )
        .param("at", at.atOffset(ZoneOffset.UTC))
        .param("requestId", requestId)
        .update() == 1

    override fun recordSubmission(requestId: UUID, ref: ProviderRequestRef): Boolean = jdbc
        .sql(
            """
            UPDATE provider_requests SET state = 'SUBMITTED', external_id = :externalId
            WHERE id = :requestId AND state IN ('SUBMITTED', 'UNKNOWN')
            """,
        ).param("externalId", ref.value).param("requestId", requestId).update() == 1

    override fun markUnknown(requestId: UUID) {
        jdbc.sql("UPDATE provider_requests SET state = 'UNKNOWN' WHERE id = :requestId AND state = 'SUBMITTED'")
            .param("requestId", requestId)
            .update()
    }

    override fun close(
        requestId: UUID, state: RequestState, actual: BigDecimal, cashAmount: BigDecimal?, cashCurrency: String?, at: Instant,
    ) {
        jdbc.sql(
            """
            UPDATE provider_requests
            SET state = :state, actual = :actual, cash_amount = :cashAmount, cash_currency = :cashCurrency, closed_at = :at
            WHERE id = :requestId
            """,
        )
            .param("state", state.name)
            .param("actual", actual)
            .param("cashAmount", cashAmount)
            .param("cashCurrency", cashCurrency)
            .param("at", at.atOffset(ZoneOffset.UTC))
            .param("requestId", requestId)
            .update()
        appendLedger(requestId, if (state == RequestState.SETTLED) "SETTLE" else "RELEASE", actual, at)
    }

    override fun findAccounts(): List<ProviderAccount> = jdbc
        .sql("SELECT $ACCOUNT_COLUMNS FROM provider_accounts ORDER BY provider, label")
        .query { rs, _ -> rs.toAccount() }
        .list()

    override fun findPrices(at: Instant): List<ProviderPrice> = jdbc
        .sql(
            """
            SELECT DISTINCT ON (provider, model, capability, unit) $PRICE_COLUMNS FROM provider_price_versions
            WHERE effective_at <= :at
            ORDER BY provider, model, capability, unit, effective_at DESC
            """,
        )
        .param("at", at.atOffset(ZoneOffset.UTC))
        .query { rs, _ -> rs.toPrice() }
        .list()

    override fun findVisiblePools(at: Instant): List<QuotaPool> = jdbc
        .sql(
            """
            SELECT $POOL_COLUMNS FROM quota_pools p
            WHERE p.id IN (
                    SELECT DISTINCT ON (q.account_id, q.pool_kind, q.unit) q.id FROM quota_pools q
                    ORDER BY q.account_id, q.pool_kind, q.unit, (q.starts_at <= :at) DESC, q.starts_at DESC)
                OR p.id IN (
                    SELECT r.pool_id FROM budget_reservations r JOIN provider_requests o ON o.id = r.request_id
                    WHERE o.state IN $OPEN_STATES)
            ORDER BY p.pool_kind, p.unit, p.starts_at
            """,
        )
        .param("at", at.atOffset(ZoneOffset.UTC))
        .query { rs, _ -> rs.toPool() }
        .list()

    override fun unknownEstimates(): Map<UUID, BigDecimal> = jdbc
        .sql(
            """
            SELECT r.pool_id, SUM(r.estimated_max) AS estimate
            FROM budget_reservations r JOIN provider_requests o ON o.id = r.request_id
            WHERE o.state = 'UNKNOWN' GROUP BY r.pool_id
            """,
        )
        .query { rs, _ -> rs.uuid("pool_id") to rs.getBigDecimal("estimate") }
        .list().toMap()

    override fun cashTotals(): List<CashTotal> = jdbc
        .sql(
            """
            SELECT account_id, cash_currency, SUM(cash_amount) AS amount, count(*) AS requests
            FROM provider_requests WHERE state = 'SETTLED'
            GROUP BY account_id, cash_currency ORDER BY cash_currency
            """,
        )
        .query { rs, _ ->
            CashTotal(
                rs.uuid("account_id"), rs.getString("cash_currency"), rs.getBigDecimal("amount"), rs.getInt("requests"),
            )
        }
        .list()

    override fun findOpenRequests(limit: Int): List<BudgetRequest> = jdbc
        .sql("SELECT $REQUEST_COLUMNS FROM provider_requests WHERE state IN $OPEN_STATES ORDER BY created_at, id LIMIT :limit")
        .param("limit", limit)
        .query { rs, _ -> rs.toRequest() }
        .list()

    /** 예약한 한도마다 한 행. 양은 예약 행에서 읽는다. RELEASE 와 SETTLE 은 `event_key` 의 자리 하나를 나눠 쓴다. */
    private fun appendLedger(requestId: UUID, kind: String, settled: BigDecimal, at: Instant) {
        val (sign, slot) = if (kind == "RESERVE") "" to "RESERVE" else "-" to "CLOSE"
        jdbc.sql(
            """
            INSERT INTO budget_ledger
                (id, request_id, pool_id, event_kind, event_key, delta_reserved, delta_settled, created_at)
            SELECT gen_random_uuid(), r.request_id, r.pool_id, :kind, r.request_id || ':' || r.pool_id || ':$slot',
                ${sign}r.estimated_max, :settled, :at
            FROM budget_reservations r WHERE r.request_id = :requestId
            """,
        )
            .param("kind", kind)
            .param("settled", settled)
            .param("at", at.atOffset(ZoneOffset.UTC))
            .param("requestId", requestId)
            .update()
    }

    /** [condition] 은 이 클래스의 고정된 글만 받는다. */
    private fun lockRequest(condition: String, value: Any): BudgetRequest? = jdbc
        .sql("SELECT $REQUEST_COLUMNS FROM provider_requests WHERE $condition FOR NO KEY UPDATE")
        .param("value", value)
        .query { rs, _ -> rs.toRequest() }
        .optional().getOrNull()

    private fun ResultSet.toAccount() = ProviderAccount(
        id = uuid("id"),
        provider = getString("provider"),
        label = getString("label"),
        sourceMode = SourceMode.valueOf(getString("source_mode")),
        enabled = getBoolean("enabled"),
    )

    private fun ResultSet.toPrice() = ProviderPrice(
        id = uuid("id"),
        provider = getString("provider"),
        model = getString("model"),
        capability = getString("capability"),
        unit = UsageUnit.valueOf(getString("unit")),
        pricePerUnit = getBigDecimal("price_per_unit"),
        currency = getString("currency"),
        effectiveAt = instant("effective_at"),
        checkedAt = instant("checked_at"),
        sourceUrl = getString("source_url"),
    )

    private fun ResultSet.toPool() = QuotaPool(
        id = uuid("id"),
        accountId = uuid("account_id"),
        kind = getString("pool_kind"),
        unit = UsageUnit.valueOf(getString("unit")),
        periodKey = getString("period_key"),
        startsAt = instant("starts_at"),
        endsAt = instant("ends_at"),
        periodUnit = PeriodUnit.valueOf(getString("period_unit")),
        anchorDay = getInt("anchor_day"),
        zoneId = getString("reset_timezone"),
        appLimit = getBigDecimal("app_limit"),
        blockedReason = getString("blocked_reason")?.let(BlockReason::valueOf),
        alertedPercent = getInt("alerted_percent"),
        version = getInt("version"),
    )

    private fun ResultSet.toObservation() = QuotaObservation(
        id = uuid("id"),
        poolId = uuid("pool_id"),
        providerRemaining = getBigDecimal("provider_remaining"),
        observedAt = instant("observed_at"),
        settledWatermark = getBigDecimal("settled_watermark"),
    )

    private fun ResultSet.toRequest() = BudgetRequest(
        id = uuid("id"),
        requestKey = getString("request_key"),
        jobId = getObject("job_id", UUID::class.java),
        accountId = uuid("account_id"),
        model = getString("model"),
        capability = getString("capability"),
        unit = UsageUnit.valueOf(getString("unit")),
        estimatedMax = getBigDecimal("estimated_max"),
        inputHash = getString("input_hash"),
        state = RequestState.valueOf(getString("state")),
        externalId = getString("external_id"),
        actual = getBigDecimal("actual"),
        cashAmount = getBigDecimal("cash_amount"),
        cashCurrency = getString("cash_currency"),
        createdAt = instant("created_at"),
    )
}
