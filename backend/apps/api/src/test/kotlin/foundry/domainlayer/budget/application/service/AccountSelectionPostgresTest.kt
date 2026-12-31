package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.error.UnprocessableRequestException
import foundry.support.BUDGET_NOW
import foundry.support.PostgresApiTest
import foundry.support.TestAccount
import foundry.support.TestPostgres
import foundry.support.count
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** P3-27 의 계정, 가격, 한도. 공급사 이름을 매번 새로 써서 다른 시험의 계정과 섞이지 않는다. */
@PostgresApiTest
class AccountSelectionPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val accounts: AccountSelection,
) {
    private val provider = "T" + "${UUID.randomUUID()}".replace("-", "").uppercase()

    @Test
    fun `only one enabled account of the provider and the mode is chosen`() {
        assertRefused(NO_ACCOUNT)
        val off = account(enabled = false).apply { voicePrice(); characters() }
        val real = account(SourceMode.OFFICIAL_API).apply { characters() }
        assertRefused(NO_ACCOUNT)

        val chosen = account().apply { characters() }
        assertEquals(chosen.id, select())
        off.enable(true)
        assertRefused("켜진 공급사 계정이 둘 이상이라 하나로 정할 수 없습니다")
        chosen.enable(false)
        assertEquals(off.id, select())
        assertEquals(emptyList<String>(), listOf(off, real, chosen).flatMap { it.states() })
    }

    @Test
    fun `the price must be known and free of cash`() {
        val account = account().apply { characters() }
        assertRefused("지금 적용되는 가격이 없습니다")
        // 그림의 가격은 음성의 것이 아니다
        account.price(UsageUnit.CHARACTERS, capability = Capability.IMAGE)
        assertRefused("지금 적용되는 가격이 없습니다")
        account.voicePrice(cash = true)
        assertRefused("현금이 드는 가격이라 쓸 수 없습니다")
    }

    /** 끝난 달의 한도는 예약이 다음 기간을 연다. 접수는 열지 않는다. */
    @ParameterizedTest
    @CsvSource("MONTH, 0, true", "MONTH, -31, true", "NONE, 0, true", "NONE, -31, false", "MONTH, 31, false")
    fun `the limit must reach this period`(period: PeriodUnit, days: Long, reaches: Boolean) {
        val account = account().apply { voicePrice() }
        account.pool("10", unit = UsageUnit.IMAGES)
        assertRefused(NO_LIMIT)
        account.characters(period, BUDGET_NOW + Duration.ofDays(days))
        if (reaches) assertEquals(account.id, select()) else assertRefused(NO_LIMIT)
        assertEquals(1, jdbc.count("quota_pools WHERE account_id = ? AND unit = 'CHARACTERS'", account.id))
    }

    /** 예약은 단위가 같은 한도 모두에 잡는다. */
    @Test
    fun `every limit of the unit must reach this period`() {
        val account = account().apply { voicePrice(); characters() }
        assertEquals(account.id, select())
        account.characters(PeriodUnit.NONE, BUDGET_NOW - Duration.ofDays(31))
        assertRefused(NO_LIMIT)
    }

    /** 모자란 한도와 차단은 실행할 때 줄마다 본다. 예약이 계정을 잠근 동안에도 기다리지 않는다. */
    @Test
    fun `what is left is not read and nothing waits for a reservation`() {
        val account = account().apply { voicePrice() }
        val pool = account.characters(limit = "0")
        jdbc.sql("UPDATE quota_pools SET blocked_reason = 'MANUAL', version = version + 1 WHERE id = ?").param(pool).update()
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().execute("SELECT 1 FROM provider_accounts WHERE id = '${account.id}' FOR UPDATE")
            assertEquals(account.id, select())
            holder.rollback()
        }
    }

    private fun account(mode: SourceMode = SourceMode.MOCK, enabled: Boolean = true) =
        TestAccount(jdbc, mode, enabled, provider, model = "speech")

    private fun TestAccount.voicePrice(cash: Boolean = false) = price(UsageUnit.CHARACTERS, cash, Capability.SPEECH)

    private fun TestAccount.characters(period: PeriodUnit = PeriodUnit.MONTH, at: Instant = BUDGET_NOW, limit: String = "10") =
        pool(limit, period, UsageUnit.CHARACTERS, at = at)

    private fun TestAccount.enable(enabled: Boolean) {
        jdbc.sql("UPDATE provider_accounts SET enabled = ? WHERE id = ?").params(enabled, id).update()
    }

    private fun select(): UUID =
        accounts.requireOnly(AccountUse(provider, SourceMode.MOCK, "speech", Capability.SPEECH, UsageUnit.CHARACTERS), BUDGET_NOW)

    private fun assertRefused(reason: String) {
        val refused = assertThrows(UnprocessableRequestException::class.java) { select() }
        assertEquals(mapOf("providerAccount" to reason), refused.reasons)
    }

    private companion object {
        const val NO_ACCOUNT = "켜진 공급사 계정이 없습니다"
        const val NO_LIMIT = "이번 기간에 쓸 수 있는 한도가 없습니다"
    }
}
