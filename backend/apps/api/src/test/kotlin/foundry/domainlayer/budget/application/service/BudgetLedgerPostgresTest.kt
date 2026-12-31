package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.adapter.out.metrics.BudgetGauges
import foundry.domainlayer.budget.domain.model.BlockReason
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.hash.stableHash
import foundry.global.metrics.MetricsSettings
import foundry.support.BUDGET_NOW
import foundry.support.MovableClock
import foundry.support.PostgresApiTest
import foundry.support.TestAccount
import foundry.support.count
import foundry.support.parseScrape
import foundry.support.poolUsage
import foundry.support.value
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** 공급사 예산의 예약, 정산, 기간, 관측. P1-18, P1-19, P1-21, P1-22. 공급사를 부르는 순서는 [ProviderCallsPostgresTest] 가 본다. */
@PostgresApiTest
class BudgetLedgerPostgresTest @Autowired constructor(private val jdbc: JdbcClient, private val ledger: BudgetLedger) {
    private val now = BUDGET_NOW
    private val tomorrow = now + Duration.ofDays(1)

    @Test
    fun `quota gauges combine active accounts but preserve the highest ratio and expire`() {
        val at = Instant.parse("2041-03-15T03:00:00Z")
        val clock = MovableClock(at)
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val settings = MetricsSettings(0, "127.0.0.1", listOf("localhost"), Duration.ofSeconds(15))
        val gauges = BudgetGauges(jdbc, registry, settings, clock)
        val labels = arrayOf("provider" to "fake", "pool" to "per_month", "unit" to "images")
        fun value(name: String) = parseScrape(registry.scrape()).value("foundry_quota_$name", *labels)
        fun open() = parseScrape(registry.scrape()).value("foundry_provider_requests_unresolved", "provider" to "fake")
        val account = TestAccount(jdbc)
        account.pool("4", at = at)
        val second = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        val pool = second.pool("16", at = at)
        TestAccount(jdbc, SourceMode.OFFICIAL_API, enabled = false).pool("0", at = at)
        val blocked = TestAccount(jdbc, SourceMode.MANUAL_IMPORT).pool("0", at = at)
        ledger.changePolicy(blocked, 1, BigDecimal.ZERO, blocked = true)
        gauges.sample()
        val before = open()
        assertTrue(value("observation_age_seconds").isNaN())
        assertEquals(1.0, value("observation_stale"))
        val request = held(account.command("3"), at)
        ledger.observe(pool, BigDecimal.TEN, at, at)
        gauges.sample()
        assertEquals(0.0, value("observation_stale"))
        assertEquals(0.0, value("observation_age_seconds"))
        assertEquals(before + 1, open())
        assertEquals(3.0, value("used"))
        assertEquals(20.0, value("limit"))
        assertEquals(0.75, value("max_ratio"))
        assertFalse(registry.scrape().contains(account.id.toString()))
        ledger.release(request.id, at)
        clock.advance(Duration.ofHours(25))
        assertTrue(value("used").isNaN())
        assertTrue(open().isNaN())
        gauges.sample()
        assertEquals(1.0, value("observation_stale"))
        assertEquals(90000.0, value("observation_age_seconds"))
        assertEquals(0.0, value("used"))
        assertEquals(before, open())
        clock.advance(Duration.ofDays(31))
        gauges.sample()
        assertTrue(value("limit").isNaN())
    }

    @Test
    fun `unknown budget labels stay bounded and a failed query clears the previous sample`() {
        val account = UUID.randomUUID()
        jdbc.sql("INSERT INTO provider_accounts (id, provider, label, source_mode) VALUES (?, 'PRIVATE_PROVIDER', ?, 'MOCK')")
            .params(account, account.toString()).update()
        jdbc.sql(
            """
            INSERT INTO quota_pools
                (id, account_id, pool_kind, unit, period_key, starts_at, ends_at, period_unit, reset_timezone, app_limit, created_at)
            VALUES (?, ?, 'PRIVATE_POOL', 'USD', 'test', '2042-01-01', '2042-02-01', 'NONE', 'UTC', 7, CURRENT_TIMESTAMP)
            """,
        ).params(UUID.randomUUID(), account).update()
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val settings = MetricsSettings(0, "127.0.0.1", listOf("localhost"), Duration.ofSeconds(15))
        var down = false
        val flaky = object : JdbcClient by jdbc {
            override fun sql(sql: String): JdbcClient.StatementSpec {
                check(!down) { "temporarily unavailable" }
                return jdbc.sql(sql)
            }
        }
        val gauges = BudgetGauges(flaky, registry, settings, MovableClock(Instant.parse("2042-01-15T12:00:00Z")))
        fun limit() = parseScrape(registry.scrape()).value("foundry_quota_limit", "provider" to "other", "pool" to "other", "unit" to "usd")
        gauges.sample()
        assertFalse("private_" in registry.scrape().lowercase())
        assertEquals(7.0, limit())
        down = true
        assertThrows(IllegalStateException::class.java) { gauges.sample() }
        assertTrue(limit().isNaN())
        assertEquals(1.0, parseScrape(registry.scrape()).value("foundry_budget_sample_failures_total"))
        down = false
        gauges.sample()
        assertEquals(7.0, limit())
    }

    /** P1-18. 세 실행이 같은 잠금을 기다리다 차례로 들어온다. */
    @Test
    fun `concurrent requests never reserve past any of their pools`() {
        val account = TestAccount(jdbc)
        val (day, month) = account.pool("5", PeriodUnit.DAY) to account.pool("2")
        val answers = account.race(3) { ledger.reserve(account.command(), now) }
        assertEquals(2, answers.count { it is Reservation.Held })
        assertEquals(BudgetRefusal.EXHAUSTED, answers.filterIsInstance<Reservation.Refused>().single().reason)
        assertEquals(listOf("2/0", "2/0"), listOf(day, month).map(jdbc::poolUsage))
        assertEquals(listOf("RESERVED", "RESERVED"), account.states())
    }

    /** P1-18. 앞의 한도를 통과해도 뒤의 한도가 막으면 앞의 예약도 없다. */
    @Test
    fun `a request that fits one pool but not the other reserves nothing`() {
        listOf("5" to "1", "1" to "5").forEach { (dayLimit, monthLimit) ->
            val account = TestAccount(jdbc)
            val pools = listOf(account.pool(dayLimit, PeriodUnit.DAY), account.pool(monthLimit))
            assertRefused(BudgetRefusal.EXHAUSTED, account.command("1.000000001"))
            assertEquals(listOf("0/0", "0/0"), pools.map(jdbc::poolUsage))
            assertEquals(emptyList<String>(), account.states())
            held(account.command("1"))
        }
    }

    @Test
    fun `a request in another unit is refused and the database rejects a mixed unit reservation`() {
        val account = TestAccount(jdbc).apply { price(UsageUnit.CREDITS) }
        val images = account.pool("5")
        assertRefused(BudgetRefusal.NO_POOL, account.command().copy(unit = UsageUnit.CREDITS))

        val credits = account.pool("5", unit = UsageUnit.CREDITS)
        val request = held(account.command())
        listOf("IMAGES" to "budget_reservations_pool_unit_fkey", "CREDITS" to "budget_reservations_request_unit_fkey")
            .forEach { (unit, constraint) ->
                assertRejected(constraint) {
                    jdbc.sql(
                        """
                        INSERT INTO budget_reservations (request_id, pool_id, account_id, unit, estimated_max, created_at)
                        VALUES (?, ?, ?, ?, 1, now())
                        """,
                    ).params(request.id, credits, account.id, unit).update()
                }
            }
        assertEquals(listOf("1/0", "0/0"), listOf(images, credits).map(jdbc::poolUsage))
    }

    @Test
    fun `the same key returns the first reservation and a different input is refused`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5")
        val command = account.command()
        val first = held(command)
        assertEquals(first.id, held(command.copy(estimatedMax = BigDecimal("1.0"))).id)
        val other = TestAccount(jdbc).also { it.pool("5") }
        listOf(
            command.copy(inputHash = stableHash("other")), command.copy(model = "other"),
            command.copy(unit = UsageUnit.CREDITS), command.copy(capability = Capability.RESEARCH),
            command.copy(accountId = other.id),
            // 보내기 전이라 잡은 것보다 많이 쓰거나 다른 공급사로 갈 수 있다
            command.copy(estimatedMax = BigDecimal(2)), command.copy(provider = "OTHER"),
            command.copy(sourceMode = SourceMode.LOCAL),
        ).forEach { assertThrows(RequestKeyReusedException::class.java) { ledger.reserve(it, now) } }
        // 보낸 뒤에는 어댑터가 바뀌어도 그 요청을 잇는다
        ledger.markSubmitting(first.id, now)
        val changed = command.copy(estimatedMax = BigDecimal(2), provider = "OTHER")
        assertTrue(ledger.reserve(changed, now) is Reservation.Pending)
        assertEquals("1/0", jdbc.poolUsage(pool))
        assertEquals(listOf(1, 0), listOf(account, other).map { it.states().size })
    }

    /** 현금이 드는 요청은 한도가 있어도 예약할 길이 없다. */
    @Test
    fun `a cash priced request and an account that is off or of another provider reserve nothing`() {
        val account = TestAccount(jdbc).apply { price(UsageUnit.USD, cash = true) }
        val pools = listOf(account.pool("5"), account.pool("5", unit = UsageUnit.USD))
        assertRefused(BudgetRefusal.CASH_NOT_ALLOWED, account.command().copy(unit = UsageUnit.USD))
        assertRefused(BudgetRefusal.PRICE_UNKNOWN, account.command().copy(model = "unpriced"))
        assertRefused(BudgetRefusal.ACCOUNT_MISMATCH, account.command().copy(provider = "OTHER"))
        assertRefused(BudgetRefusal.ACCOUNT_MISMATCH, account.command().copy(sourceMode = SourceMode.OFFICIAL_API))
        assertEquals(listOf("0/0", "0/0"), pools.map(jdbc::poolUsage))

        val disabled = TestAccount(jdbc, enabled = false).also { it.pool("5") }
        assertRefused(BudgetRefusal.ACCOUNT_DISABLED, disabled.command())
        assertEquals(emptyList<String>(), account.states() + disabled.states())
    }

    /** 정한 적이 없는 한도는 0 이다. 저장할 때 반올림되는 양은 예약하지 않는다. */
    @Test
    fun `an unset limit and an amount the database would round reserve nothing`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("0")
        assertRefused(BudgetRefusal.EXHAUSTED, account.command("0.000000001"))
        listOf("0", "-1", "0.0000000001", "1000000000000").forEach {
            assertThrows(IllegalArgumentException::class.java, { account.command(it) }, it)
        }
        ledger.changePolicy(pool, 1, BigDecimal("999999999999.999999999"), blocked = false)
        held(account.command("999999999999.999999999"))
        assertEquals("999999999999.999999999/0", jdbc.poolUsage(pool))
    }

    /** P3-24. 첫 행은 SQL 로 넣고 그 뒤는 정책으로 바꾼다. 어느 쪽으로도 상한을 넘지 못한다. */
    @Test
    fun `a character limit stops at the cap and other units do not`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("500000", unit = UsageUnit.CHARACTERS)
        val cap = "quota_pools_characters_cap"
        listOf("500001", "500000.000000001").forEach { over ->
            assertRejected(cap) { TestAccount(jdbc).pool(over, unit = UsageUnit.CHARACTERS) }
            assertRejected(cap) { jdbc.sql("UPDATE quota_pools SET app_limit = ? WHERE id = ?").params(BigDecimal(over), pool).update() }
            val refused = assertThrows(UnprocessableRequestException::class.java) {
                ledger.changePolicy(pool, 1, BigDecimal(over), blocked = false)
            }
            assertEquals(setOf("appLimit"), refused.reasons.keys)
        }
        // 하루 한도는 날마다 새로 차서 한 달 상한을 넘긴다
        assertRejected(cap) { TestAccount(jdbc).pool("1", PeriodUnit.DAY, UsageUnit.CHARACTERS) }
        assertEquals(2, ledger.changePolicy(pool, 1, BigDecimal("499999"), blocked = false).version)
        assertEquals(3, ledger.changePolicy(pool, 2, BigDecimal("500000"), blocked = false).version)
        val images = account.pool("500001")
        assertEquals(2, ledger.changePolicy(images, 1, BigDecimal("500002"), blocked = false).version)
    }

    /** P1-19. 같은 정산 둘이 겹쳐도 하나만 적힌다. */
    @Test
    fun `the same settlement delivered twice is recorded once`() {
        val account = TestAccount(jdbc)
        val pools = listOf(account.pool("5", PeriodUnit.DAY), account.pool("5"))
        val request = submitted(account.command("2"))
        val receipt = account.receipt(request, "1")
        val answers = account.race(2) { ledger.settle(request.id, receipt, now) }
        assertEquals(setOf(Settlement.APPLIED, Settlement.ALREADY_APPLIED), answers.toSet())
        assertEquals(Settlement.ALREADY_APPLIED, ledger.settle(request.id, account.receipt(request, "1.00"), tomorrow))
        assertEquals(listOf("0/1", "0/1"), pools.map(jdbc::poolUsage))
        assertEquals(4, jdbc.count("budget_ledger WHERE request_id = ?", request.id))
    }

    /** P1-19. UNKNOWN 이 정산의 자리를 차지하지 않는다. */
    @Test
    fun `a settlement after an unknown result is applied`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5")
        val request = submitted(account.command("2"))
        val unknown = account.receipt(request, null, UsageOutcome.UNKNOWN)
        assertEquals(Settlement.APPLIED, ledger.settle(request.id, unknown, now))
        assertEquals(Settlement.ALREADY_APPLIED, ledger.settle(request.id, unknown, now))
        assertEquals(listOf("UNKNOWN"), account.states())
        assertEquals("2/0", jdbc.poolUsage(pool))
        assertEquals(1, notifications("provider-request:${request.id}:unknown"))
        assertEquals(Settlement.APPLIED, ledger.settle(request.id, account.receipt(request, "1"), now))
        assertEquals("0/1", jdbc.poolUsage(pool))

        // 응답을 잃어 이미 UNKNOWN 인 요청
        val lost = submitted(account.command("2"))
        ledger.markUnknown(lost.id)
        assertEquals(Settlement.ALREADY_APPLIED, ledger.settle(lost.id, account.receipt(lost, null, UsageOutcome.UNKNOWN), now))
        assertEquals(1, notifications("provider-request:${lost.id}:unknown"))
    }

    @Test
    fun `a different second settlement changes nothing`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5")
        val settled = submitted(account.command("2"))
        ledger.settle(settled.id, account.receipt(settled, "1"), now)
        val released = submitted(account.command("2"))
        assertEquals(Settlement.APPLIED, ledger.release(released.id, now))
        assertEquals(Settlement.ALREADY_APPLIED, ledger.release(released.id, now))

        val conflicts = listOf(
            ledger.settle(settled.id, account.receipt(settled, "0.5"), now),
            ledger.settle(settled.id, account.receipt(settled, "0", UsageOutcome.RELEASED), now),
            ledger.settle(settled.id, account.receipt(settled, null, UsageOutcome.UNKNOWN), now),
            ledger.release(settled.id, now),
            ledger.settle(released.id, account.receipt(released, "0"), now),
        )
        assertEquals(setOf(Settlement.CONFLICT), conflicts.toSet())
        assertEquals("0/1", jdbc.poolUsage(pool))
        assertEquals(setOf("SETTLED", "RELEASED"), account.states().toSet())
        assertEquals(null, blockedReason(pool))
    }

    /** 닫은 뒤에 더 썼다는 영수증이 왔다. 원장은 고치지 않지만 그대로 더 쓰게 두지도 않는다. */
    @ParameterizedTest
    @CsvSource("2, 0, UNEXPECTED_USAGE", "1, 0.01, CASH_CHARGED")
    fun `a larger usage after closing blocks the pool and changes no record`(actual: String, cash: String, reason: String) {
        val account = TestAccount(jdbc, SourceMode.LOCAL)
        val pool = account.pool("10")
        val (settled, released) = List(2) { submitted(account.command("2")) }
        ledger.settle(settled.id, account.receipt(settled, "1"), now)
        ledger.release(released.id, now)
        listOf(settled to 2, released to 4).forEach { (request, version) ->
            val late = account.receipt(request, actual).copy(cashAmount = BigDecimal(cash), currency = "USD")
            assertEquals(Settlement.CONFLICT, ledger.settle(request.id, late, now))
            assertEquals(reason, blockedReason(pool))
            assertEquals(1, notifications("provider-request:${request.id}:more:$actual:$cash:USD"))
            // 사람이 보고 푼 뒤에 같은 영수증이 다시 와도 되돌리지 않는다
            ledger.changePolicy(pool, version, BigDecimal.TEN, blocked = false)
            assertEquals(Settlement.CONFLICT, ledger.settle(request.id, late, now))
            assertEquals(null, blockedReason(pool))
        }
        assertEquals("0/1", jdbc.poolUsage(pool))
        assertEquals(setOf("SETTLED", "RELEASED"), account.states().toSet())
    }

    /** 사람이 닫은 뒤에 멈춰 있던 실행이 깨어나 적는다. */
    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `a late record does not reopen a closed request`(output: CapturedOutput) {
        val account = TestAccount(jdbc).also { it.pool("5") }
        val request = submitted(account.command())
        ledger.release(request.id, now)
        ledger.recordSubmission(request.id, ProviderRequestRef("late"))
        ledger.markUnknown(request.id)
        assertFalse(ledger.markSubmitting(request.id, now))
        assertEquals(listOf("RELEASED"), account.states())
        assertEquals(0, jdbc.count("provider_requests WHERE id = ? AND external_id IS NOT NULL", request.id))
        // 풀었으니 다시 살 수 있다. 참조를 아는 곳은 로그뿐이다
        assertEquals(1, notifications("provider-request:${request.id}:accepted-late"))
        assertTrue("requestId=${request.id} ref=late" in output.out, output.out)

        val paid = submitted(account.command())
        assertEquals(Settlement.APPLIED, ledger.settle(paid.id, account.receipt(paid, "1"), now))
        ledger.recordSubmission(paid.id, ProviderRequestRef("late"))
        assertEquals(0, notifications("provider-request:${paid.id}:accepted-late"))
    }

    @Test
    fun `a receipt of another request or an amount the database would round is refused`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5")
        val request = held(account.command("2"))
        val receipt = account.receipt(request, "1")
        fun assertMismatch(fields: Set<String>, changed: UsageReceipt) {
            val mismatch = assertThrows(ReceiptMismatchException::class.java) { ledger.settle(request.id, changed, now) }
            assertEquals(fields, mismatch.fields)
        }
        // 보낸 적이 없는 요청이 썼을 수 없다
        assertMismatch(setOf("outcome"), receipt)
        assertTrue(ledger.markSubmitting(request.id, now))
        assertFalse(ledger.markSubmitting(request.id, now))
        assertMismatch(
            setOf("requestKey", "provider", "capability", "unit", "estimatedMax"),
            receipt.copy(
                requestKey = "other", provider = "OTHER", capability = Capability.RESEARCH, unit = UsageUnit.CREDITS,
                estimatedMax = BigDecimal(3),
            ),
        )
        assertMismatch(setOf("sourceMode"), receipt.copy(sourceMode = SourceMode.LOCAL))
        assertMismatch(setOf("currency"), receipt.copy(currency = "usd"))
        listOf("0.0000000001", "1000000000000").forEach { assertMismatch(setOf("actual"), receipt.copy(actual = BigDecimal(it))) }
        assertEquals("2/0", jdbc.poolUsage(pool))
        assertEquals(listOf("SUBMITTED"), account.states())
    }

    /** 예약은 계정만 잠그므로, 하나라도 잠그지 않으면 예약이 읽은 값이 판단하는 동안 바뀐다. */
    @Test
    fun `settling observing and changing the policy wait for the account`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5")
        val (settled, released) = List(2) { submitted(account.command()) }
        account.race(1) { ledger.settle(settled.id, account.receipt(settled, "1"), now) }
        account.race(1) { ledger.release(released.id, now) }
        account.race(1) { ledger.observe(pool, BigDecimal(5), now, now) }
        // 같은 버전을 읽은 둘 중 하나만 바꾼다
        val changes = account.race(2) { runCatching { ledger.changePolicy(pool, 1, BigDecimal(6 + it), blocked = false) } }
        assertEquals(listOf(2), changes.mapNotNull { it.getOrNull()?.version })
        assertTrue(changes.single { it.isFailure }.exceptionOrNull() is VersionConflictException)
    }

    /** 추정이 틀렸거나 현금이 든 것은 사람이 봐야 한다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `usage over the estimate or in cash blocks the pool until it is opened`(cash: Boolean) {
        val account = TestAccount(jdbc, SourceMode.LOCAL)
        val pool = account.pool("10")
        val request = submitted(account.command("2"))
        val receipt = account.receipt(request, if (cash) "2" else "3")
        ledger.settle(request.id, if (cash) receipt.copy(cashAmount = BigDecimal("0.01"), currency = "USD") else receipt, now)
        assertEquals(if (cash) "0/2" else "0/3", jdbc.poolUsage(pool))
        assertRefused(BudgetRefusal.POOL_BLOCKED, account.command())
        assertEquals(if (cash) "CASH_CHARGED" else "UNEXPECTED_USAGE", blockedReason(pool))
        assertEquals(1, notifications("provider-request:${request.id}:blocked"))

        val ten = BigDecimal.TEN
        assertThrows(VersionConflictException::class.java) { ledger.changePolicy(pool, 1, ten, blocked = false) }
        assertEquals(2, ledger.changePolicy(pool, 2, ten, blocked = true).version, "그대로 막아 두면 이유도 남는다")
        assertEquals(3, ledger.changePolicy(pool, 2, ten, blocked = false).version)
        held(account.command())
        assertEquals(BlockReason.MANUAL, ledger.changePolicy(pool, 3, ten, blocked = true).blockedReason)
        assertRefused(BudgetRefusal.POOL_BLOCKED, account.command())
    }

    @Test
    fun `the ledger rejects updates deletes and truncation`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        val pool = account.pool("5")
        ledger.observe(pool, BigDecimal(5), now, now)
        val request = held(account.command())
        listOf(
            "UPDATE budget_ledger SET delta_reserved = 2 WHERE pool_id = '$pool'",
            "DELETE FROM budget_ledger WHERE pool_id = '$pool'",
            "TRUNCATE budget_ledger",
            "UPDATE budget_reservations SET estimated_max = 2 WHERE pool_id = '$pool'",
            "DELETE FROM budget_reservations WHERE pool_id = '$pool'",
            "UPDATE quota_observations SET provider_remaining = 9 WHERE pool_id = '$pool'",
            "UPDATE quota_pools SET ends_at = ends_at + INTERVAL '1 day' WHERE id = '$pool'",
            "UPDATE provider_accounts SET source_mode = 'MOCK' WHERE id = '${account.id}'",
            "UPDATE provider_price_versions SET unit = 'USD' WHERE model = '${account.model}'",
            "UPDATE provider_requests SET estimated_max = 2 WHERE id = '${request.id}'",
            "DELETE FROM provider_requests WHERE id = '${request.id}'",
            "TRUNCATE provider_requests CASCADE",
        ).forEach { assertRejected("append-only table") { jdbc.sql(it).update() } }
        assertEquals("1/0", jdbc.poolUsage(pool))
    }

    /** 한도와 가격의 첫 행은 손으로 넣는다. 앱이 읽지 못하거나 다르게 읽을 행은 넣을 때 거절된다. */
    @Test
    fun `the database rejects rows that the app would misread`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        val (day, once) = account.pool("5", PeriodUnit.DAY) to account.pool("5", PeriodUnit.NONE)
        listOf(day, once).forEach { ledger.observe(it, BigDecimal(5), now, now) }
        val request = submitted(account.command())
        ledger.recordSubmission(request.id, ProviderRequestRef("first"))

        /** 있는 행을 [changes] 만 바꿔 다시 넣는다. */
        fun insert(table: String, where: String, id: Any, changes: String) = jdbc.sql(
            "INSERT INTO $table SELECT (jsonb_populate_record(t, CAST(? AS jsonb))).* FROM $table t WHERE $where = ?",
        ).params(changes, id).update()

        val rule = "quota_pools_period_rule"
        listOf(
            """{"ends_at": "2026-12-17T00:00+09"}""" to rule,
            """{"starts_at": "2026-12-15T01:00+09"}""" to rule,
            """{"ends_at": "2026-12-16T01:00+09"}""" to rule,
            """{"period_unit": "MONTH"}""" to rule,
            """{"period_unit": "MONTH", "starts_at": "2026-12-02T00:00+09", "ends_at": "2027-01-02T00:00+09"}""" to rule,
            """{"period_unit": "MONTH", "starts_at": "2026-12-01T00:00+09", "ends_at": "2026-12-31T00:00+09"}""" to rule,
            """{"reset_timezone": "UTC"}""" to rule,
            """{"reset_timezone": "KST"}""" to "quota_pools_reset_timezone_format",
            """{"reset_timezone": "asia/seoul"}""" to "quota_pools_reset_timezone_format",
            """{"app_limit": "NaN"}""" to "quota_pools_app_limit",
        ).forEach { (changes, constraint) -> assertRejected(constraint) { insert("quota_pools", "id", day, changes) } }
        assertRejected("not recognized") { insert("quota_pools", "id", once, """{"reset_timezone": "Asia/Nowhere"}""") }
        // 자정에 시계를 바꾸는 곳이다. 그 전날과 다음 날, 그 달까지 앱이 만드는 기간을 그대로 받는다
        listOf("America/Havana", "America/Santiago").forEach { zone ->
            val rules = ZoneId.of(zone).rules
            val changing = TestAccount(jdbc)
            generateSequence(rules.nextTransition(now)) { rules.nextTransition(it.instant) }.take(2).forEach {
                val at = it.instant.atZone(ZoneId.of(zone))
                (-1L..1L).forEach { days ->
                    changing.pool("5", PeriodUnit.DAY, zone = zone, at = at.plusDays(days).toInstant())
                }
                changing.pool("5", zone = zone, at = it.instant)
            }
        }

        listOf(
            """{"cash_free": false}""" to "cash_free",
            """{"cash_free": false, "currency": "USD", "price_per_unit": "NaN"}""" to "price_positive",
        ).forEach { (changes, constraint) ->
            assertRejected("provider_price_versions_$constraint") {
                insert("provider_price_versions", "model", account.model, changes)
            }
        }
        listOf("provider_remaining" to "remaining", "settled_watermark" to "watermark").forEach { (column, constraint) ->
            assertRejected("quota_observations_$constraint") {
                insert("quota_observations", "pool_id", day, """{"$column": "NaN"}""")
            }
        }
        listOf("estimated_max" to "NaN", "external_id" to "a b").forEach { (column, value) ->
            assertRejected("provider_requests_$column") {
                insert("provider_requests", "id", request.id, """{"$column": "$value"}""")
            }
        }
        assertRejected("budget_ledger_deltas") {
            insert("budget_ledger", "pool_id", day, """{"delta_reserved": "NaN"}""")
        }

        val other = TestAccount(jdbc)
        val (otherPool, unused) = other.pool("5") to account.pool("5")
        listOf(
            """{"pool_id": "$otherPool"}""" to "budget_reservations_pool_unit_fkey",
            """{"pool_id": "$otherPool", "account_id": "${other.id}"}""" to "budget_reservations_request_unit_fkey",
            """{"pool_id": "$unused", "estimated_max": 2}""" to "budget_reservations_request_unit_fkey",
        ).forEach { (changes, constraint) ->
            assertRejected(constraint) { insert("budget_reservations", "pool_id", day, changes) }
        }
        listOf(
            "submit_started_at = now()", "submit_started_at = NULL, external_id = NULL, state = 'RESERVED'",
            "external_id = 'second'", "external_id = NULL",
        ).forEach {
            assertRejected("append-only table") {
                jdbc.sql("UPDATE provider_requests SET $it WHERE id = ?").param(request.id).update()
            }
        }
    }

    /** 앱의 상태 검사가 빠져도 예약 하나를 두 번 닫지 못한다. */
    @Test
    fun `the database closes a reservation only once`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5")
        val request = submitted(account.command())
        ledger.settle(request.id, account.receipt(request, "1"), now)
        assertRejected("append-only table") {
            jdbc.sql("UPDATE provider_requests SET state = 'UNKNOWN' WHERE id = ?").param(request.id).update()
        }
        fun append(kind: String, key: String) = jdbc.sql(
            """
            INSERT INTO budget_ledger (id, request_id, pool_id, event_kind, event_key, delta_reserved, created_at)
            VALUES (gen_random_uuid(), ?, ?, ?, ?, -1, now())
            """,
        ).params(request.id, pool, kind, "${request.id}:$pool:$key").update()
        listOf("RELEASE", "SETTLE").forEach { assertRejected("budget_ledger_event_key") { append(it, "CLOSE") } }
        assertRejected("budget_ledger_event_key_derived") { append("RELEASE", "RELEASE") }
        assertEquals("0/1", jdbc.poolUsage(pool))
    }

    /** #46. 한 계정에서도 월 크레딧과 하루 횟수는 서로의 예약이나 다음 기간 잔액에 영향을 주지 않는다. */
    @Test
    fun `monthly credit reservations race independently of daily quota and settle in the original month`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        account.price(UsageUnit.USD)
        account.price(UsageUnit.QUOTA_UNITS)
        val month = account.pool("100", PeriodUnit.MONTH, UsageUnit.USD)
        val day = account.pool("1", PeriodUnit.DAY, UsageUnit.QUOTA_UNITS)
        ledger.observe(month, BigDecimal("0.37"), now, now)
        ledger.observe(day, BigDecimal.ONE, now, now)
        val daily = account.command().copy(unit = UsageUnit.QUOTA_UNITS)
        held(daily)
        val answers = account.race(2) {
            ledger.reserve(account.command("0.37").copy(unit = UsageUnit.USD), now)
        }
        val credit = answers.filterIsInstance<Reservation.Held>().single().request
        assertEquals(BudgetRefusal.EXHAUSTED, answers.filterIsInstance<Reservation.Refused>().single().reason)
        assertTrue(ledger.markSubmitting(credit.id, now))
        assertEquals(listOf("0.37/0", "1/0"), listOf(month, day).map(jdbc::poolUsage))

        val next = Instant.parse("2026-12-31T15:00:00Z") // 서울의 1월 1일 0시
        val command = account.command("1").copy(unit = UsageUnit.USD)
        assertRefused(BudgetRefusal.OBSERVATION_MISSING, command, next)
        val january = account.periods(PeriodUnit.MONTH).last()
        ledger.observe(january, BigDecimal.ONE, next, next)
        held(command, next)
        ledger.settle(credit.id, account.receipt(credit, "0.35"), next)
        assertEquals(listOf("0/0.35", "1/0", "1/0"), listOf(month, january, day).map(jdbc::poolUsage))
    }

    /** P1-21. 다음 기간을 연 뒤에 온 비용은 그 기간의 한도를 쓰지 않고, 초과했으면 지금의 한도도 막는다. */
    @Test
    fun `a late settlement lands in the period that reserved it`() {
        val account = TestAccount(jdbc)
        val yesterday = account.pool("5", PeriodUnit.DAY)
        val (late, over) = List(2) { submitted(account.command("2")) }
        held(account.command("5"), tomorrow)
        val today = account.periods(PeriodUnit.DAY).last()
        ledger.settle(late.id, account.receipt(late, "1"), tomorrow)
        assertEquals(listOf("2/1", "5/0"), listOf(yesterday, today).map(jdbc::poolUsage))
        assertEquals(null, blockedReason(today))
        ledger.settle(over.id, account.receipt(over, "3"), tomorrow)
        assertEquals(listOf("0/4", "5/0"), listOf(yesterday, today).map(jdbc::poolUsage))
        assertEquals(listOf("UNEXPECTED_USAGE", "UNEXPECTED_USAGE"), listOf(yesterday, today).map(::blockedReason))
    }

    /** P1-21 */
    @Test
    fun `the next period copies the policy, starts empty and is created once`() {
        val account = TestAccount(jdbc)
        val first = account.pool("1", PeriodUnit.DAY)
        held(account.command())
        ledger.changePolicy(first, 1, BigDecimal(2), blocked = false)
        val answers = account.race(3) { ledger.reserve(account.command(), tomorrow) }
        assertEquals(2, answers.count { it is Reservation.Held })
        val (previous, next) = account.periods(PeriodUnit.DAY)
        assertEquals(listOf("1/0", "2/0"), listOf(previous, next).map(jdbc::poolUsage))
        // 며칠을 비워도 중간 기간은 만들지 않는다. 지난 기간의 정책을 바꾸면 지금의 한도가 그대로라 거절한다
        held(account.command(), now + Duration.ofDays(5))
        assertEquals(3, account.periods(PeriodUnit.DAY).size)
        assertThrows(VersionConflictException::class.java) { ledger.changePolicy(next, 1, BigDecimal(9), blocked = false) }

        ledger.changePolicy(account.periods(PeriodUnit.DAY).last(), 1, BigDecimal(2), blocked = true)
        assertRefused(BudgetRefusal.POOL_BLOCKED, account.command(), now + Duration.ofDays(6))
        assertEquals("MANUAL", blockedReason(account.periods(PeriodUnit.DAY).last()))
    }

    @Test
    fun `a pool without a period rule ends for good`() {
        val account = TestAccount(jdbc)
        account.pool("5", PeriodUnit.NONE)
        held(account.command())
        assertRefused(BudgetRefusal.NO_POOL, account.command(), now + Duration.ofDays(31))
        assertEquals(1, account.periods(PeriodUnit.NONE).size)
    }

    /** 다른 worker 의 시계가 조금 빨라 다음 기간을 먼저 열었다. */
    @Test
    fun `a period opened early by another clock does not stop the current one`() {
        val account = TestAccount(jdbc)
        val current = account.pool("5", PeriodUnit.DAY)
        held(account.command(), tomorrow)
        held(account.command())
        assertEquals("1/0", jdbc.poolUsage(current))
    }

    /** P1-22. 관측한 값에 이미 들어 있는 사용량은 빼지 않고, 관측 뒤의 사용량과 열린 예약은 뺀다. */
    @Test
    fun `usage settled before an observation is not subtracted twice`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        val pool = account.pool("100")
        ledger.observe(pool, BigDecimal(10), now, now)
        fun settle(actual: String, at: Instant) = submitted(account.command(actual), at)
            .let { ledger.settle(it.id, account.receipt(it, actual), at) }
        settle("4", now + Duration.ofMinutes(1))
        assertRefused(BudgetRefusal.EXHAUSTED, account.command("6.1"), now + Duration.ofMinutes(1))

        // 앞의 4 는 이미 빠진 값이고 뒤의 1 은 아니다
        settle("1", now + Duration.ofMinutes(3))
        val later = now + Duration.ofMinutes(4)
        val seen = ledger.observe(pool, BigDecimal(6), now + Duration.ofMinutes(2), later)
        assertEquals(0, seen.settledWatermark.compareTo(BigDecimal(4)))
        assertRefused(BudgetRefusal.EXHAUSTED, account.command("5.1"), later)
        held(account.command("3"), later)
        assertRefused(BudgetRefusal.EXHAUSTED, account.command("2.1"), later)
        held(account.command("2"), later)
    }

    /** P1-22. 공급사 쪽 잔량이 없는 계정은 관측 없이 예약한다. 다른 테스트의 모의 계정이 그렇다. */
    @Test
    fun `a pool without a fresh observation refuses new requests`() {
        val account = TestAccount(jdbc, SourceMode.MANUAL_IMPORT)
        val pool = account.pool("100", PeriodUnit.DAY)
        val month = account.pool("100")
        repeat(2) { assertRefused(BudgetRefusal.OBSERVATION_MISSING, account.command()) }
        assertEquals(1, notifications("quota-pool:$pool:observation:null"))
        val day = Duration.ofHours(24)
        val old = ledger.observe(month, BigDecimal(50), now - day - Duration.ofSeconds(1), now)
        ledger.observe(pool, BigDecimal(50), now - Duration.ofHours(1), now)
        assertRefused(BudgetRefusal.OBSERVATION_STALE, account.command())
        assertEquals(1, notifications("quota-pool:$month:observation:${old.id}"))
        assertEquals(emptyList<String>(), account.states())
        ledger.observe(month, BigDecimal(50), now - day, now)
        held(account.command())
        // 다음 기간에는 관측이 없다
        assertRefused(BudgetRefusal.OBSERVATION_MISSING, account.command(), tomorrow)
    }

    /** 공급사에 많이 남았어도 사람이 정한 상한까지만 쓴다. */
    @Test
    fun `an observation above the app limit does not raise it`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        ledger.observe(account.pool("5"), BigDecimal(50), now, now)
        assertRefused(BudgetRefusal.EXHAUSTED, account.command("5.1"))
        held(account.command("5"))
    }

    /** 하루의 첫 예약이 관측이 없어 거절되기 전에 사람이 먼저 적을 수 있다. */
    @Test
    fun `an observation opens the current period`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        val yesterday = account.pool("5", PeriodUnit.DAY)
        // 어제 본 값은 오늘의 것이 아니다. 거절하면 연 기간도 남지 않는다
        assertUnobserved(yesterday, "observedAt", now, at = tomorrow)
        assertEquals(listOf(yesterday), account.periods(PeriodUnit.DAY))

        val seen = ledger.observe(yesterday, BigDecimal(5), tomorrow, tomorrow)
        assertEquals(listOf(yesterday, seen.poolId), account.periods(PeriodUnit.DAY))
        held(account.command(), tomorrow)
        assertEquals("1/0", jdbc.poolUsage(seen.poolId))
        // 오늘의 행이 있거나 이어지지 않는 한도면 끝난 기간이다
        assertUnobserved(yesterday, "poolId", tomorrow, at = tomorrow)
        val nextMonth = now + Duration.ofDays(31)
        assertUnobserved(account.pool("5", PeriodUnit.NONE), "poolId", nextMonth, at = nextMonth)
    }

    @Test
    fun `an observation older than the latest is refused`() {
        val pool = TestAccount(jdbc, SourceMode.OFFICIAL_API).pool("100", PeriodUnit.DAY)
        val seenAt = Instant.parse("2026-12-15T02:00:00.123456400Z")
        ledger.observe(pool, BigDecimal(5), seenAt, now)
        listOf(seenAt, seenAt - Duration.ofSeconds(1), now + Duration.ofSeconds(1), now - Duration.ofHours(13))
            .forEach { assertUnobserved(pool, "observedAt", it) }
        listOf("-1", "0.0000000001", "1000000000000")
            .forEach { assertUnobserved(pool, "providerRemaining", now, remaining = it) }
        assertEquals(1, jdbc.count("quota_observations WHERE pool_id = ?", pool))
        ledger.observe(pool, BigDecimal(5), now, now)
    }

    /** 50·80·95 는 기록만 한다. 거절은 남은 것이 있는지에 따라 다른 이름으로 한 번씩 알리고, 상한을 바꾸면 다시 센다. */
    @Test
    fun `each warning level is recorded once per period and refusals notify once per limit`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("100", PeriodUnit.DAY)
        fun alerted(pool: UUID) = jdbc.sql("SELECT alerted_percent FROM quota_pools WHERE id = ?").param(pool)
            .query(Int::class.java).single()
        fun sent(version: Int) = listOf("short", "exhausted").map { notifications("quota-pool:$pool:$version:$it") }
        val levels = listOf("49", "1", "30", "14", "1").map {
            held(account.command(it))
            alerted(pool)
        }
        assertEquals(listOf(0, 50, 80, 80, 95), levels)
        // 5 가 남았다. 큰 요청이 거절된 것은 소진이 아니다
        repeat(2) { assertRefused(BudgetRefusal.EXHAUSTED, account.command("5.1")) }
        assertEquals(95 to listOf(1, 0), alerted(pool) to sent(1))
        held(account.command("5"))
        repeat(2) { assertRefused(BudgetRefusal.EXHAUSTED, account.command()) }
        assertEquals(100 to listOf(1, 1), alerted(pool) to sent(1))

        ledger.changePolicy(pool, 1, BigDecimal(200), blocked = false)
        assertEquals(0, alerted(pool))
        held(account.command("100"))
        repeat(2) { assertRefused(BudgetRefusal.EXHAUSTED, account.command()) }
        assertEquals(100 to listOf(0, 1), alerted(pool) to sent(2))
        ledger.changePolicy(pool, 2, BigDecimal("200.0"), blocked = true)
        assertEquals(100, alerted(pool), "상한이 그대로면 경고도 그대로다")
        ledger.changePolicy(pool, 3, BigDecimal(200), blocked = false)
        held(account.command(), tomorrow)
        assertEquals(0, alerted(account.periods(PeriodUnit.DAY).last()))
    }

    /** 이미지 요청 하나. 작업과 키는 매번 새것이다. */
    private fun TestAccount.command(estimatedMax: String = "1") = UUID.randomUUID().let {
        ReserveCommand(
            "$it:1", it, id, "FAKE", sourceMode, model, Capability.IMAGE, UsageUnit.IMAGES, BigDecimal(estimatedMax),
            stableHash("바다"),
        )
    }

    private fun TestAccount.receipt(request: BudgetRequest, actual: String?, outcome: UsageOutcome = UsageOutcome.SETTLED) =
        UsageReceipt(
            request.requestKey, "FAKE", Capability.valueOf(request.capability), request.unit, request.estimatedMax, actual?.let(::BigDecimal),
            outcome, sourceMode, now,
            cashAmount = if (sourceMode == SourceMode.MOCK) BigDecimal.ZERO else null,
            currency = if (sourceMode == SourceMode.MOCK) "USD" else null,
        )

    private fun held(command: ReserveCommand, at: Instant = now): BudgetRequest =
        when (val answer = ledger.reserve(command, at)) {
            is Reservation.Held -> answer.request
            is Reservation.Refused -> error("예약하지 못했습니다: ${answer.reason}")
            else -> error("예약하지 못했습니다: $answer")
        }

    private fun submitted(command: ReserveCommand, at: Instant = now) =
        held(command, at).also { assertTrue(ledger.markSubmitting(it.id, at)) }

    private fun assertRefused(reason: BudgetRefusal, command: ReserveCommand, at: Instant = now) =
        assertEquals(reason, (ledger.reserve(command, at) as? Reservation.Refused)?.reason)

    private fun assertUnobserved(
        pool: UUID, field: String, observedAt: Instant, at: Instant = now, remaining: String = "1",
    ) {
        val refused = assertThrows(UnprocessableRequestException::class.java) {
            ledger.observe(pool, BigDecimal(remaining), observedAt, at)
        }
        assertEquals(setOf(field), refused.reasons.keys)
    }

    private fun blockedReason(pool: UUID): String? = jdbc.sql("SELECT blocked_reason FROM quota_pools WHERE id = ?")
        .param(pool).query { rs, _ -> listOf(rs.getString(1)) }.single().single()

    private fun notifications(subject: String) = jdbc.count(
        "notifications WHERE kind = 'QUOTA_OR_CREDIT' AND event_id = ?", UUID.nameUUIDFromBytes(subject.toByteArray()),
    )

    private fun assertRejected(reason: String, action: () -> Unit) {
        val rejected = assertThrows(DataIntegrityViolationException::class.java, action)
        assertTrue(reason in rejected.message.orEmpty(), rejected.message)
    }
}
