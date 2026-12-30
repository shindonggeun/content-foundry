package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.publishing.domain.model.DailyPerformance
import foundry.domainlayer.publishing.domain.model.DurationBand
import foundry.domainlayer.publishing.domain.model.VideoProduction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class SummarizeVideoPerformanceTest {
    private val channel = UUID(1, 1)
    private val other = UUID(1, 2)
    private val day = LocalDate.of(2026, 1, 1)
    private val collected = Instant.parse("2026-01-05T00:00:00Z")
    private val service = SummarizeVideoPerformance()

    private fun video(id: Int, method: String = "촬영", seconds: Int = 30) =
        VideoProduction(channel, UUID(0, id.toLong()), method, seconds, "파도", "왜 움직일까", "낮음", 5)

    private fun row(id: Int, views: Long?, offset: Long = 0) =
        DailyPerformance(channel, video(id).videoId, day.plusDays(offset), collected, views)

    private fun summary(videos: List<VideoProduction>, rows: List<DailyPerformance>, days: Long = 1) =
        service.summarize(channel, day, day.plusDays(days - 1), videos, rows)

    @Test
    fun `같은 영상 ID라도 다른 채널의 제작 정보와 일별 기록을 거절한다`() {
        assertThrows<IllegalArgumentException> {
            summary(listOf(video(1).copy(channelId = other)), listOf(row(1, 2)))
        }
        assertThrows<IllegalArgumentException> {
            summary(listOf(video(1)), listOf(row(1, 2), row(1, 100).copy(channelId = other)))
        }
        assertThrows<IllegalArgumentException> { summary(listOf(video(1)), listOf(row(2, 1))) }
    }

    @Test
    fun `실제 0은 표본이고 누락된 조회와 기록 없는 날짜는 합계를 알 수 없다`() {
        val result = summary(
            (1..4).map { video(it) },
            listOf(row(1, 0), row(1, 0, 1), row(2, 8), row(2, null, 1), row(3, 4)), 2,
        )
        assertEquals(listOf(2, 1, 1, 0), result.videos.map { it.observedDays })
        assertEquals(listOf(0.toBigInteger(), null, null, null), result.videos.map { it.periodViews })
        assertNull(result.videos[1].days.last().views)
        val group = result.byMethod.groups.single()
        assertEquals(4, group.videoCount)
        assertEquals(1, group.sampleSize)
        assertEquals(BigDecimal("0.00"), group.meanViews)
    }

    @Test
    fun `빈 채널과 조회가 하나도 없는 그룹은 평균과 추천을 만들지 않는다`() {
        assertEquals(emptyList<VideoSummary>(), summary(emptyList(), emptyList()).videos)
        val result = summary(listOf(video(1)), listOf(row(1, null)))
        assertNull(result.byMethod.groups.single().totalViews)
        assertNull(result.byDuration.groups.single().meanViews)
        assertNull(result.byMethod.recommendation)
    }

    @Test
    fun `최신 일별 기록으로 교체하고 중복과 입력 순서 및 기간 밖 기록은 결과에 영향이 없다`() {
        val updated = row(1, 0).copy(
            fetchedAt = collected.plusSeconds(1), watchSeconds = 0, averageWatchSeconds = 0.0, subscriberDelta = -2,
        )
        val rows = listOf(updated, row(1, 7), row(1, 10, 1), updated, row(1, 12, -1), row(2, 9), row(2, 11, 2))
        val videos = listOf(video(2), video(1), video(1))
        val result = summary(videos, rows, 2)
        assertEquals(result, summary(videos.reversed(), rows.reversed(), 2))
        assertEquals(listOf(video(1), video(2)), result.videos.map { it.production })
        assertEquals(listOf(updated, row(1, 10, 1)), result.videos.first().days)
        assertEquals(10.toBigInteger(), result.videos.first().periodViews)
        assertEquals(listOf(row(2, 9)), result.videos.last().days)
    }

    @Test
    fun `최신 기록의 조회 누락을 이전 값으로 채우지 않는다`() {
        val missing = row(1, null).copy(fetchedAt = collected.plusSeconds(5), watchSeconds = 7)
        val result = summary(listOf(video(1)), listOf(row(1, 99), missing))
        assertEquals(missing, result.videos.single().days.single())
        assertNull(result.videos.single().periodViews)
    }

    @Test
    fun `같은 시각의 충돌이나 한 영상의 서로 다른 제작 정보를 거절한다`() {
        assertThrows<IllegalArgumentException> { summary(listOf(video(1)), listOf(row(1, 1), row(1, 0))) }
        assertThrows<IllegalArgumentException> { summary(listOf(video(1), video(1, "합성")), emptyList()) }
    }

    @Test
    fun `일별 행이 많아도 비교 가능한 영상이 충분한 그룹이 둘 미만이면 보류한다`() {
        val videos = (1..6).map { if (it <= 3) video(it, "A", 29) else video(it, "B", 60) }
        val rows = (1..6).flatMap { id -> (0L..4L).map { row(id, if (id == 6 && it == 1L) null else 10L * id, it) } }
        val result = summary(videos, rows, 5)
        assertEquals(listOf(3, 2), result.byMethod.groups.map { it.sampleSize })
        assertNull(result.byMethod.recommendation)
        assertNull(result.byDuration.recommendation)
    }

    @Test
    fun `제작 방식과 길이를 독립 비교하고 총합보다 편당 평균이 높은 그룹과 비교 근거를 반환한다`() {
        val videos = (1..7).map { video(it, if (it <= 3) "B" else "A", if (it <= 4) 29 else 60) }
        val rows = (1..7).map { row(it, if (it <= 3) 12 else 10) }
        val result = summary(videos.reversed(), rows)
        assertEquals(listOf("A", "B"), result.byMethod.groups.map { it.key })
        val method = requireNotNull(result.byMethod.recommendation)
        assertEquals(ViewGroup("B", 3, 3, 36.toBigInteger()), method.leading)
        assertEquals(ViewGroup("A", 4, 4, 40.toBigInteger()), method.runnerUp)
        val length = requireNotNull(result.byDuration.recommendation)
        assertEquals(DurationBand.UNDER_30, length.leading.key)
        assertEquals(BigDecimal("11.50"), length.leading.meanViews)
        assertEquals(DurationBand.AT_LEAST_60, length.runnerUp.key)
        assertEquals(DurationBand.FROM_30_TO_59, video(1, seconds = 30).durationBand)
        assertEquals(DurationBand.FROM_30_TO_59, video(1, seconds = 59).durationBand)
    }

    @Test
    fun `표본 크기가 달라도 평균 동률이면 추천하지 않고 합계는 Long 범위를 넘어도 보존한다`() {
        val videos = (1..7).map { video(it, if (it <= 3) "B" else "A") }
        val result = summary(videos, (1..7).map { row(it, Long.MAX_VALUE) })
        assertNull(result.byMethod.recommendation)
        assertEquals(Long.MAX_VALUE.toBigInteger() * 4.toBigInteger(), result.byMethod.groups.first().totalViews)
    }

    @Test
    fun `설정한 최소 표본을 적용하고 소수의 높은 조회는 순위에서 제외한다`() {
        val videos = listOf(video(1, "A"), video(2, "A"), video(3, "B"), video(4, "B"), video(5, "C"))
        val rows = listOf(row(1, 0), row(2, 0), row(3, 0), row(4, 1), row(5, 100))
        assertNull(summary(videos, rows).byMethod.recommendation)
        val result = SummarizeVideoPerformance(2).summarize(channel, day, day, videos, rows)
        assertEquals(2, result.minimumVideos)
        val reason = requireNotNull(result.byMethod.recommendation)
        assertEquals("B", reason.leading.key)
        assertEquals("A", reason.runnerUp.key)
        assertNull(result.byDuration.recommendation)
    }

    @Test
    fun `표시 평균이 같아도 원래 비율로 비교하고 공동 차순위는 정렬 순서를 따른다`() {
        // C는 1/14, A와 B는 1/15로 모두 소수 둘째 자리에서 0.07로 표시된다.
        val videos = (1..44).map { video(it, if (it <= 14) "C" else if (it <= 29) "B" else "A") }
        val rows = (1..44).map { row(it, if (it in listOf(1, 15, 30)) 1 else 0) }
        val result = summary(videos, rows)
        val reason = requireNotNull(result.byMethod.recommendation)
        assertEquals(BigDecimal("0.07"), reason.leading.meanViews)
        assertEquals(reason.leading.meanViews, reason.runnerUp.meanViews)
        assertEquals("C", reason.leading.key)
        assertEquals("A", reason.runnerUp.key)
        assertEquals(result, summary(videos.reversed(), rows.reversed()))
    }

    @Test
    fun `유효하지 않은 기준과 음수 조회는 거절한다`() {
        assertThrows<IllegalArgumentException> { SummarizeVideoPerformance(1) }
        assertThrows<IllegalArgumentException> { summary(emptyList(), emptyList(), 0) }
        assertThrows<IllegalArgumentException> { row(1, -1) }
        assertThrows<IllegalArgumentException> { row(1, 0).copy(averageWatchSeconds = Double.NaN) }
        assertThrows<IllegalArgumentException> { video(1, seconds = 0) }
    }
}
