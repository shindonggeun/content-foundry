package foundry.domainlayer.budget.domain.model

import java.time.Instant
import java.time.ZoneId

/** 한도가 초기화되는 주기. NONE 은 한 번 쓰고 끝나는 한도다. */
enum class PeriodUnit { DAY, MONTH, NONE }

/** [startsAt] 은 포함하고 [endsAt] 은 포함하지 않는다. */
data class Period(val key: String, val startsAt: Instant, val endsAt: Instant)

/**
 * [now] 가 속한 기간. NONE 이면 null 이다. 날짜는 [zone] 의 달력으로 세므로 시계가 바뀌는 날은 24시간이 아니다.
 * MONTH 는 달마다 [anchorDay] 일에 시작한다. 28 일까지만 받아 모든 달에 그 날이 있다.
 */
fun periodAt(unit: PeriodUnit, anchorDay: Int, zone: ZoneId, now: Instant): Period? {
    val today = now.atZone(zone).toLocalDate()
    val (start, end) = when (unit) {
        PeriodUnit.DAY -> today to today.plusDays(1)
        PeriodUnit.MONTH -> {
            val thisMonth = today.withDayOfMonth(anchorDay)
            val start = if (thisMonth > today) thisMonth.minusMonths(1) else thisMonth
            start to start.plusMonths(1)
        }
        PeriodUnit.NONE -> return null
    }
    return Period("$start", start.atStartOfDay(zone).toInstant(), end.atStartOfDay(zone).toInstant())
}
