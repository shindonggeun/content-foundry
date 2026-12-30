package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.publishing.domain.model.DailyPerformance
import foundry.domainlayer.publishing.domain.model.DurationBand
import foundry.domainlayer.publishing.domain.model.VideoProduction
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID

data class VideoSummary(
    val production: VideoProduction,
    val days: List<DailyPerformance>,
    val observedDays: Int,
    val periodViews: BigInteger?,
)

data class ViewGroup<K>(
    val key: K,
    val videoCount: Int,
    val sampleSize: Int,
    val totalViews: BigInteger?,
) {
    val meanViews: BigDecimal?
        get() = totalViews?.toBigDecimal()?.divide(sampleSize.toBigDecimal(), 2, RoundingMode.HALF_UP)
}

/** 같은 기간 영상당 평균 조회가 높은 두 그룹과 각각의 분자·분모를 검토 근거로 남긴다. */
data class RecommendationEvidence<K>(val leading: ViewGroup<K>, val runnerUp: ViewGroup<K>)

data class ViewComparison<K>(
    val groups: List<ViewGroup<K>>,
    val recommendation: RecommendationEvidence<K>?,
)

data class PerformanceSummary(
    val channelId: UUID,
    val from: LocalDate,
    val through: LocalDate,
    val minimumVideos: Int,
    val videos: List<VideoSummary>,
    val byMethod: ViewComparison<String>,
    val byDuration: ViewComparison<DurationBand>,
)

class SummarizeVideoPerformance(private val minimumVideos: Int = 3) {
    init {
        require(minimumVideos >= 2)
    }

    fun summarize(
        channelId: UUID,
        from: LocalDate,
        through: LocalDate,
        productions: List<VideoProduction>,
        daily: List<DailyPerformance>,
    ): PerformanceSummary {
        require(from <= through)
        require(productions.all { it.channelId == channelId })
        val unique = productions.distinct()
        val videos = unique.associateBy { it.videoId }
        require(videos.size == unique.size) { "한 영상의 제작 정보가 서로 다릅니다." }
        require(daily.all { it.channelId == channelId && it.videoId in videos })

        val periodDays = through.toEpochDay() - from.toEpochDay() + 1
        val rows = daily.filter { it.day in from..through }.groupBy { it.videoId }
        val summaries = videos.values.sortedBy { it.videoId }.map { video ->
            val days = rows[video.videoId].orEmpty().groupBy { it.day }.toSortedMap().values.map { latest(it) }
            val views = days.mapNotNull { it.views }
            // 날짜 자체가 없거나 조회만 비어 있으면 같은 기간의 합계로 비교하지 않는다.
            val total = if (views.size.toLong() == periodDays) views.sumOf { it.toBigInteger() } else null
            VideoSummary(video, days, views.size, total)
        }
        return PerformanceSummary(
            channelId, from, through, minimumVideos, summaries,
            compare(summaries) { it.method },
            compare(summaries) { it.durationBand },
        )
    }

    private fun latest(rows: List<DailyPerformance>): DailyPerformance {
        val row = rows.maxBy { it.fetchedAt }
        require(rows.all { it.fetchedAt != row.fetchedAt || it == row }) { "같은 수집 시각에 값이 다릅니다." }
        return row
    }

    private fun <K : Comparable<K>> compare(
        videos: List<VideoSummary>,
        key: (VideoProduction) -> K,
    ): ViewComparison<K> {
        val groups = videos.groupBy { key(it.production) }.toSortedMap().map { (name, members) ->
            val views = members.mapNotNull { it.periodViews }
            ViewGroup(name, members.size, views.size, views.reduceOrNull(BigInteger::add))
        }
        // 표시용 반올림이나 부동소수점 오차가 순위와 동률에 영향을 주지 않게 한다.
        val byMean = Comparator<ViewGroup<K>> { a, b ->
            val left = requireNotNull(a.totalViews) * b.sampleSize.toBigInteger()
            val right = requireNotNull(b.totalViews) * a.sampleSize.toBigInteger()
            right.compareTo(left)
        }
        val ranked = groups.filter { it.sampleSize >= minimumVideos }.sortedWith(byMean)
        val evidence = if (ranked.size >= 2 && byMean.compare(ranked[0], ranked[1]) != 0) {
            RecommendationEvidence(ranked[0], ranked[1])
        } else null
        return ViewComparison(groups, evidence)
    }
}
