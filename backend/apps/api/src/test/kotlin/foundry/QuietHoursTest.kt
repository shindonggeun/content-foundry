package foundry

import foundry.application.notification.QuietHours
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.DateTimeException
import java.time.Instant

/** P3-12: 조용한 시간의 끝을 사용자의 벽시계로 구한다. */
class QuietHoursTest {
    /** 서울은 UTC+9 이다. 시작은 포함하고 끝은 포함하지 않는다. */
    @ParameterizedTest
    @CsvSource(
        // 23:00 ~ 07:00
        "1380, 420, 2026-12-27T13:59:59Z,",
        "1380, 420, 2026-12-27T14:00:00Z, 2026-12-27T22:00:00Z",
        "1380, 420, 2026-12-27T15:00:00Z, 2026-12-27T22:00:00Z",
        "1380, 420, 2026-12-27T21:59:59Z, 2026-12-27T22:00:00Z",
        "1380, 420, 2026-12-27T22:00:00Z,",
        // 09:30 ~ 18:00
        "570, 1080, 2026-12-27T00:29:59Z,",
        "570, 1080, 2026-12-27T00:30:00Z, 2026-12-27T09:00:00Z",
        "570, 1080, 2026-12-27T09:00:00Z,",
        // 자정에 끝나거나 시작함
        "1320, 0, 2026-12-27T13:30:00Z, 2026-12-27T15:00:00Z",
        "1320, 0, 2026-12-27T15:00:00Z,",
        "0, 360, 2026-12-27T15:00:00Z, 2026-12-27T21:00:00Z",
    )
    fun `end of quiet hours`(start: Int, end: Int, now: Instant, expected: Instant?) =
        assertEquals(expected, QuietHours(start, end, "Asia/Seoul").endOfQuiet(now))

    /** 뉴욕은 2026-03-08 02:00 에 한 시간을 건너뛰고 2026-11-01 02:00 에 한 시간을 되돌린다. */
    @ParameterizedTest
    @CsvSource(
        // 22:00 ~ 07:00. 밤이 한 시간 짧거나 길다
        "1320, 420, 2026-03-08T03:00:00Z, 2026-03-08T11:00:00Z",
        "1320, 420, 2026-11-01T02:00:00Z, 2026-11-01T12:00:00Z",
        // 끝나는 02:30 이 없는 날은 02:00 이 03:00 으로 바뀌는 순간 끝난다
        "60, 150, 2026-03-08T06:10:00Z, 2026-03-08T07:00:00Z",
        "60, 150, 2026-03-08T06:59:59Z, 2026-03-08T07:00:00Z",
        "60, 150, 2026-03-08T07:00:00Z,",
        // 01:30 이 두 번 온다. 두 번째 01:10 에는 첫 01:30 이 이미 지났으므로 1분 뒤에 다시 본다
        "1380, 90, 2026-11-01T05:10:00Z, 2026-11-01T05:30:00Z",
        "1380, 90, 2026-11-01T06:10:00Z, 2026-11-01T06:11:00Z",
    )
    fun `daylight saving changes keep the wall clock`(start: Int, end: Int, now: Instant, expected: Instant?) =
        assertEquals(expected, QuietHours(start, end, "America/New_York").endOfQuiet(now))

    @Test
    fun `unknown zone is reported to the caller`() {
        assertThrows(DateTimeException::class.java) { QuietHours(0, 60, "Mars/Olympus").endOfQuiet(Instant.EPOCH) }
    }

    @ParameterizedTest
    @CsvSource("60, 60", "-1, 60", "60, 1440")
    fun `values the database rejects are rejected first`(start: Int, end: Int) {
        assertThrows(IllegalArgumentException::class.java) { QuietHours(start, end, "Asia/Seoul") }
    }
}
