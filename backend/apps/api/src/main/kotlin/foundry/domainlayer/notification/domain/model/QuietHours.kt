package foundry.domainlayer.notification.domain.model

import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * 푸시를 미루는 시간. [zoneId] 의 벽시계로 [startMinute] 부터 [endMinute] 전까지이고 값은 자정부터 센 분이다.
 * [startMinute] 가 더 크면 자정을 넘는다.
 */
class QuietHours(val startMinute: Int, val endMinute: Int, val zoneId: String) {
    init {
        require(startMinute in 0 until DAY && endMinute in 0 until DAY) { "0~${DAY - 1} 분이어야 합니다" }
        // 같으면 종일인지 꺼짐인지 알 수 없다
        require(startMinute != endMinute) { "시작과 끝이 같습니다" }
    }

    /**
     * [now] 가 조용한 시간이면 끝나는 시각, 아니면 null.
     * @throws DateTimeException [zoneId] 가 지금 JVM 의 시간대 목록에 없다
     */
    fun endOfQuiet(now: Instant): Instant? {
        val local = now.atZone(ZoneId.of(zoneId))
        val minute = local.hour * 60 + local.minute
        val overnight = startMinute > endMinute
        val quiet = if (overnight) minute >= startMinute || minute < endMinute else minute in startMinute until endMinute
        if (!quiet) return null
        val endDay = local.toLocalDate().plusDays(if (overnight && minute >= startMinute) 1 else 0)
        val wall = endDay.atTime(LocalTime.ofSecondOfDay(endMinute * 60L))
        // 시계가 끝 시각을 건너뛰는 날에는 건너뛰는 순간 끝난다. atZone 은 건너뛴 만큼 늦춘다
        val gap = local.zone.rules.getTransition(wall)?.takeIf { it.isGap }
        val end = gap?.instant ?: wall.atZone(local.zone).toInstant()
        // 시계를 되돌리는 날에는 겹친 시각의 앞쪽이 골라져 끝이 이미 지났을 수 있다
        return if (end > now) end else now.plus(Duration.ofMinutes(1))
    }

    private companion object {
        const val DAY = 24 * 60
    }
}
