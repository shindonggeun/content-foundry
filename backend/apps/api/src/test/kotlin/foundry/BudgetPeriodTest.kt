package foundry

import foundry.application.budget.Period
import foundry.application.budget.PeriodUnit
import foundry.application.budget.periodAt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Instant
import java.time.ZoneId

/** P1-21: 한도의 기간을 초기화 시간대의 달력으로 구한다. */
class BudgetPeriodTest {
    /** 뉴욕은 2026-03-08 에 한 시간을 건너뛰고 2026-11-01 에 한 시간을 되돌린다. */
    @ParameterizedTest
    @CsvSource(
        "Asia/Seoul, 2026-12-27T14:59:59Z, 2026-12-27, 2026-12-26T15:00:00Z, 2026-12-27T15:00:00Z",
        "Asia/Seoul, 2026-12-27T15:00:00Z, 2026-12-28, 2026-12-27T15:00:00Z, 2026-12-28T15:00:00Z",
        "America/New_York, 2026-03-08T12:00:00Z, 2026-03-08, 2026-03-08T05:00:00Z, 2026-03-09T04:00:00Z",
        "America/New_York, 2026-11-02T04:59:59Z, 2026-11-01, 2026-11-01T04:00:00Z, 2026-11-02T05:00:00Z",
    )
    fun `a day period follows the pool's time zone across a clock change`(
        zone: String, now: Instant, key: String, startsAt: Instant, endsAt: Instant,
    ) = assertEquals(Period(key, startsAt, endsAt), periodAt(PeriodUnit.DAY, 1, ZoneId.of(zone), now))

    @ParameterizedTest
    @CsvSource(
        "1, 2026-12-31T23:59:59Z, 2026-12-01, 2027-01-01",
        "15, 2026-12-14T23:59:59Z, 2026-11-15, 2026-12-15",
        "15, 2026-12-15T00:00:00Z, 2026-12-15, 2027-01-15",
        "28, 2026-03-01T00:00:00Z, 2026-02-28, 2026-03-28",
    )
    fun `a month period starts on its anchor day`(anchorDay: Int, now: Instant, start: String, end: String) = assertEquals(
        Period(start, Instant.parse("${start}T00:00:00Z"), Instant.parse("${end}T00:00:00Z")),
        periodAt(PeriodUnit.MONTH, anchorDay, ZoneId.of("UTC"), now),
    )

    @Test
    fun `a pool without a period rule has no next period`() =
        assertNull(periodAt(PeriodUnit.NONE, 1, ZoneId.of("UTC"), Instant.EPOCH))
}
