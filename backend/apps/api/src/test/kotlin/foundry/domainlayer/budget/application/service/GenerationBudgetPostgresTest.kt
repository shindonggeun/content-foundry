package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.service.GenerationBudgetDecision.Fits
import foundry.domainlayer.budget.application.service.GenerationBudgetDecision.Refused
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.GOOGLE_SPEECH
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.GOOGLE_VIDEO
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.OPENAI_IMAGE
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.YOUTUBE_UPLOAD
import foundry.domainlayer.budget.domain.model.Period
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.budget.domain.model.periodAt
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.hash.stableHash
import foundry.support.BUDGET_NOW
import foundry.support.PostgresApiTest
import foundry.support.TestAccount
import foundry.support.count
import foundry.support.poolUsage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset.UTC
import java.util.UUID

/** #46. 테스트 DB 안에서만 한도와 관측을 만든다. 단건 예약과 늦은 정산은 BudgetLedgerPostgresTest에서 확인한다. */
@PostgresApiTest
internal class GenerationBudgetPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val ledger: BudgetLedger,
    private val budget: GenerationBudget,
    private val reservations: GenerationBudgetReservation,
) {
    private val now = BUDGET_NOW

    @Test
    fun `monthly credits characters and daily uploads must each fit without transferring spare capacity`() {
        val google = account("GOOGLE")
        val image = pool(account("OPENAI"), UsageUnit.USD, "5")
        val video = pool(google, UsageUnit.USD, "10")
        val speech = pool(google, UsageUnit.CHARACTERS, "1000")
        val upload = pool(account("YOUTUBE"), UsageUnit.QUOTA_UNITS, "2", PeriodUnit.DAY)
        val needs = listOf(
            image.need(OPENAI_IMAGE, "0.13"), image.need(OPENAI_IMAGE, "0.17"),
            video.need(GOOGLE_VIDEO, "10"), speech.need(GOOGLE_SPEECH, "500"), upload.need(YOUTUBE_UPLOAD, "1"),
        )
        val result = budget.decide(needs, now) as Fits
        assertEquals(Instant.parse("2026-12-16T00:00:00Z"), result.expiresAt)
        assertEquals(4, result.pools.size)
        val costs = result.pools.associate { it.poolId to it.demand.plainText() }
        assertEquals(mapOf(image.id to "0.3", video.id to "10", speech.id to "500", upload.id to "1"), costs)
        listOf(
            image.need(OPENAI_IMAGE, "4.71"), video.need(GOOGLE_VIDEO, "0.01"),
            speech.need(GOOGLE_SPEECH, "501"), upload.need(YOUTUBE_UPLOAD, "2"),
        ).forEach {
            assertEquals(GenerationBudgetRefusal.EXHAUSTED, (budget.decide(needs + it, now) as Refused).reason)
        }
        listOf(image, video, speech, upload).forEach { assertEquals("0/0", jdbc.poolUsage(it.id)) }
    }

    @Test
    fun `an open reservation reduces the limit without deducting previously observed settlements again`() {
        val image = pool(account("OPENAI"), UsageUnit.USD, "10", kind = "IMAGE_CREDIT")
        val model = "test-${image.account}"
        jdbc.sql(
            """
            INSERT INTO provider_price_versions
                (id, provider, model, capability, unit, cash_free, effective_at, checked_at)
            VALUES (?, 'OPENAI', ?, 'IMAGE', 'USD', true, 'epoch', 'epoch')
            """,
        ).params(UUID.randomUUID(), model).update()
        fun hold(at: Instant) = UUID.randomUUID().let { job ->
            val command = ReserveCommand(
                "$job:1", job, image.account, "OPENAI", SourceMode.OFFICIAL_API, model,
                Capability.IMAGE, UsageUnit.USD, BigDecimal("2"), stableHash("test"),
            )
            (ledger.reserve(command, at) as Reservation.Held).request
        }
        val first = hold(now)
        check(ledger.markSubmitting(first.id, now))
        val receipt = UsageReceipt(
            first.requestKey, "OPENAI", Capability.IMAGE, UsageUnit.USD, first.estimatedMax, BigDecimal.ONE,
            UsageOutcome.SETTLED, SourceMode.OFFICIAL_API, now, null, null,
        )
        ledger.settle(first.id, receipt, now)
        val later = now.plusSeconds(1)
        ledger.observe(image.id, BigDecimal("6"), later, later)
        hold(later)
        val fits = budget.decide(listOf(image.need(OPENAI_IMAGE, "4")), later) as Fits
        assertEquals("4", fits.pools.single().remaining!!.plainText())
        assertEquals(GenerationBudgetRefusal.EXHAUSTED, refused(image.need(OPENAI_IMAGE, "4.01"), later))
        assertEquals("2/1", jdbc.poolUsage(image.id))
    }

    @Test
    fun `first partial credit is limited by confirmed balance and ends without renewal`() {
        val end = now.plusSeconds(600)
        val first = pool(account("OPENAI"), UsageUnit.USD, "100", PeriodUnit.NONE, Period("partial", now, end), "2.03")
        val need = first.need(OPENAI_IMAGE, "2.03")
        val fits = budget.decide(listOf(need), now) as Fits
        assertEquals("2.03", fits.pools.single().remaining!!.plainText())
        assertEquals(end, fits.expiresAt)
        assertEquals(GenerationBudgetRefusal.EXHAUSTED, refused(first.need(OPENAI_IMAGE, "2.04")))
        assertEquals(GenerationBudgetRefusal.POOL_INACTIVE, refused(need, now.minusSeconds(1)))
        assertEquals(GenerationBudgetRefusal.POOL_INACTIVE, refused(need, end))
    }

    @Test
    fun `no credit is inferred from unknown future or stale observations`() {
        val credit = pool(account("OPENAI"), UsageUnit.USD, "2", observed = null)
        val need = credit.need(OPENAI_IMAGE, "2")
        assertEquals(GenerationBudgetRefusal.OBSERVATION_MISSING, refused(need))
        ledger.observe(credit.id, BigDecimal.TEN, now, now)
        assertEquals(GenerationBudgetRefusal.OBSERVATION_FUTURE, refused(need, now.minusSeconds(1)))
        val deadline = now + Duration.ofHours(24)
        val decision = budget.decide(listOf(need), now) as Fits
        assertEquals(deadline, decision.expiresAt)
        assertEquals("2", decision.pools.single().remaining!!.plainText())
        assertEquals(GenerationBudgetRefusal.OBSERVATION_STALE, refused(need, deadline))
        ledger.changePolicy(credit.id, 1, BigDecimal.TEN, blocked = true)
        assertEquals(GenerationBudgetRefusal.POOL_BLOCKED, refused(need))
    }

    @Test
    fun `a different daily cap also constrains monthly credit and an old period id never spends the new grant`() {
        val owner = account("OPENAI")
        val month = pool(owner, UsageUnit.USD, "20")
        pool(owner, UsageUnit.USD, "1", PeriodUnit.DAY)
        assertEquals(GenerationBudgetRefusal.EXHAUSTED, refused(month.need(OPENAI_IMAGE, "2")))
        val next = Instant.parse("2027-01-01T00:00:00Z")
        ledger.observe(month.id, BigDecimal.TEN, next, next)
        assertEquals(GenerationBudgetRefusal.POOL_MISMATCH, refused(month.need(OPENAI_IMAGE, "1"), next))
    }

    @Test
    fun `a demand cannot use another provider unit or a fraction of a count`() {
        val image = pool(account("OPENAI"), UsageUnit.USD, "1")
        val chars = pool(account("GOOGLE"), UsageUnit.CHARACTERS, "100")
        assertEquals(GenerationBudgetRefusal.ACCOUNT_MISMATCH, refused(image.need(GOOGLE_VIDEO, "1")))
        assertEquals(GenerationBudgetRefusal.POOL_MISMATCH, refused(chars.need(GOOGLE_VIDEO, "1")))
        for (amount in listOf("0", "-1", "0.5")) {
            assertEquals(GenerationBudgetRefusal.INVALID_DEMAND, refused(chars.need(GOOGLE_SPEECH, amount)))
        }
        assertEquals(GenerationBudgetRefusal.INVALID_DEMAND, refused(image.need(OPENAI_IMAGE, "0.0000000001")))
    }

    @Test
    fun `the period must match the purpose even if the label looks right and disabled accounts cannot spend`() {
        val owner = account("YOUTUBE")
        val wrong = pool(owner, UsageUnit.QUOTA_UNITS, "10", PeriodUnit.MONTH, kind = "PER_DAY")
        val need = wrong.need(YOUTUBE_UPLOAD, "1")
        assertEquals(GenerationBudgetRefusal.POOL_MISMATCH, refused(need))
        jdbc.sql("UPDATE provider_accounts SET enabled = false WHERE id = ?").param(owner).update()
        assertEquals(GenerationBudgetRefusal.ACCOUNT_DISABLED, refused(need))
    }

    @Test
    fun `second refusal rolls back the first request reservations and ledger entries`() {
        val first = TestAccount(jdbc)
        val second = TestAccount(jdbc)
        val day = first.pool("3", PeriodUnit.DAY)
        val items = listOf(first.item(first.pool("2")), second.item(second.pool("1")))
        val failure = assertThrows(PlanBudgetRefused::class.java) { reservations.reserve(items, now) }
        assertEquals(BudgetRefusal.EXHAUSTED, failure.reason)
        assertEquals(emptyList<String>(), first.states())
        assertEquals(emptyList<String>(), second.states())
        for (pool in items.map { it.poolId } + day) {
            assertEquals(0, jdbc.count("budget_reservations WHERE pool_id = ?", pool))
            assertEquals(0, jdbc.count("budget_ledger WHERE pool_id = ?", pool))
        }
    }

    @Test
    fun `replaying a full plan in reverse returns the same requests even at the cap`() {
        val account = TestAccount(jdbc)
        val month = account.pool("4")
        val day = account.pool("4", PeriodUnit.DAY)
        val plan = listOf(account.item(month), account.item(month))
        val held = reservations.reserve(plan, now)
        val replay = reservations.reserve(plan.reversed(), now.plusSeconds(1))
        held.forEach { assertEquals(true, it.requestKey.matches(Regex("plan:[0-9a-f]{64}"))) }
        assertEquals(held.map { it.id }.reversed(), replay.map { it.id })
        assertEquals(listOf("RESERVED", "RESERVED"), account.states())
        for (pool in listOf(day, month)) {
            assertEquals("4/0", jdbc.poolUsage(pool))
            assertEquals(2, jdbc.count("budget_reservations WHERE pool_id = ?", pool))
            assertEquals(2, jdbc.count("budget_ledger WHERE pool_id = ?", pool))
        }
    }

    @Test
    fun `opposite order plans racing for the same accounts cannot overdraw or partially reserve`() {
        val first = TestAccount(jdbc)
        val second = TestAccount(jdbc)
        val a = first.pool("3")
        val b = second.pool("4")
        val results = first.race(2) { index ->
            val items = listOf(first.item(a), second.item(b))
            try {
                val held = reservations.reserve(if (index == 0) items else items.reversed(), now)
                assertEquals(2, held.size)
                null
            } catch (e: PlanBudgetRefused) {
                e.reason
            }
        }
        assertEquals(1, results.count { it == null })
        assertEquals(1, results.count { it == BudgetRefusal.EXHAUSTED })
        assertEquals("2/0", jdbc.poolUsage(a))
        assertEquals("2/0", jdbc.poolUsage(b))
        assertEquals(listOf("RESERVED"), first.states())
        assertEquals(listOf("RESERVED"), second.states())
    }

    @Test
    fun `concurrent retries reserve each job once`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("10")
        val plan = listOf(account.item(pool), account.item(pool))
        val answers = account.race(2) { reservations.reserve(plan, now).map { it.id } }
        assertEquals(answers.first(), answers.last())
        assertEquals("4/0", jdbc.poolUsage(pool))
    }

    @Test
    fun `conflicting retries cannot replace release or extend existing reservations`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("10")
        val item = account.item(pool)
        val request = reservations.reserve(listOf(item), now).single()
        val changedKey = item.copy(command = item.command.copy(requestKey = "other-" + item.command.requestKey))
        val changedJob = item.copy(command = item.command.copy(jobId = UUID.randomUUID()))
        for (plan in listOf(listOf(changedKey), listOf(changedJob), listOf(item, account.item(pool)))) {
            assertThrows(PlanReservationConflict::class.java) { reservations.reserve(plan, now) }
        }
        assertEquals("2/0", jdbc.poolUsage(pool))
        ledger.release(request.id, now)
        assertThrows(PlanReservationConflict::class.java) { reservations.reserve(listOf(item), now) }
        assertEquals("0/0", jdbc.poolUsage(pool))
    }

    @Test
    fun `a retry cannot carry a previous reservation into a new period or added cap`() {
        val account = TestAccount(jdbc)
        val month = account.pool("10")
        val item = account.item(month)
        reservations.reserve(listOf(item), now)
        val day = account.pool("5", PeriodUnit.DAY)
        assertThrows(PlanReservationConflict::class.java) { reservations.reserve(listOf(item), now) }
        assertEquals("0/0", jdbc.poolUsage(day))
        assertEquals("2/0", jdbc.poolUsage(month))

        val other = TestAccount(jdbc)
        val original = other.item(other.pool("10"))
        reservations.reserve(listOf(original), now)
        val next = now.plus(Duration.ofDays(31))
        val nextPool = other.pool("10", at = next)
        assertThrows(PlanReservationConflict::class.java) {
            reservations.reserve(listOf(original.copy(poolId = nextPool)), next)
        }
        assertEquals("0/0", jdbc.poolUsage(nextPool))
        assertEquals("2/0", jdbc.poolUsage(original.poolId))
    }

    @Test
    fun `a different account pool or duplicate job cannot be reserved`() {
        val first = TestAccount(jdbc)
        val second = TestAccount(jdbc)
        val item = first.item(first.pool("10"))
        val wrong = item.copy(poolId = second.pool("10"))
        val failure = assertThrows(PlanBudgetRefused::class.java) { reservations.reserve(listOf(wrong), now) }
        assertEquals(BudgetRefusal.NO_POOL, failure.reason)
        assertThrows(IllegalArgumentException::class.java) { reservations.reserve(listOf(item, item), now) }
        assertEquals(emptyList<String>(), first.states())
    }

    private fun TestAccount.item(pool: UUID): PlanBudgetItem {
        val job = UUID.randomUUID()
        val command = ReserveCommand(
            "$job:1", job, id, "FAKE", sourceMode, model, Capability.IMAGE, UsageUnit.IMAGES,
            BigDecimal("2"), stableHash("test", job.toString()),
        )
        return PlanBudgetItem(pool, command)
    }

    private fun refused(need: GenerationBudgetDemand, at: Instant = now) =
        (budget.decide(listOf(need), at) as Refused).reason

    private class Pool(val account: UUID, val id: UUID) {
        fun need(purpose: GenerationBudgetPurpose, amount: String) =
            GenerationBudgetDemand(purpose, account, id, BigDecimal(amount))
    }

    private fun account(provider: String): UUID = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO provider_accounts (id, provider, label, source_mode, enabled) VALUES (?, ?, ?, 'OFFICIAL_API', true)")
            .params(it, provider, it.toString()).update()
    }

    private fun pool(
        account: UUID, unit: UsageUnit, limit: String, cycle: PeriodUnit = PeriodUnit.MONTH,
        period: Period = checkNotNull(periodAt(cycle, 1, UTC, now)), observed: String? = limit,
        kind: String = "PER_$cycle",
    ): Pool {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO quota_pools
                (id, account_id, pool_kind, unit, period_key, starts_at, ends_at, period_unit, reset_timezone, app_limit, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'UTC', ?, ?)
            """,
        ).params(
            id, account, kind, unit.name, period.key, period.startsAt.atOffset(UTC), period.endsAt.atOffset(UTC),
            cycle.name, BigDecimal(limit), now.atOffset(UTC),
        ).update()
        if (observed != null) ledger.observe(id, BigDecimal(observed), now, now)
        return Pool(account, id)
    }
}
