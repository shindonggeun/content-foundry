package foundry.domainlayer.publishing.domain.model

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

enum class DurationBand { UNDER_30, FROM_30_TO_59, AT_LEAST_60 }

data class VideoProduction(
    val channelId: UUID,
    val videoId: UUID,
    val method: String,
    val durationSeconds: Int,
    val topic: String,
    val hook: String? = null,
    val voice: String? = null,
    val quotaUnits: Long? = null,
) {
    init {
        require(method.isNotBlank() && method == method.trim())
        require(durationSeconds > 0)
        require(topic.isNotBlank())
        require(hook == null || hook.isNotBlank())
        require(voice == null || voice.isNotBlank())
        require(quotaUnits == null || quotaUnits >= 0)
    }

    val durationBand: DurationBand
        get() = when {
            durationSeconds < 30 -> DurationBand.UNDER_30
            durationSeconds < 60 -> DurationBand.FROM_30_TO_59
            else -> DurationBand.AT_LEAST_60
        }

    override fun toString() = "VideoProduction(channelId=$channelId, videoId=$videoId)"
}

/** 수집하지 않은 지표는 null이다. 구독자 순변화는 음수일 수 있다. */
data class DailyPerformance(
    val channelId: UUID,
    val videoId: UUID,
    val day: LocalDate,
    val fetchedAt: Instant,
    val views: Long?,
    val watchSeconds: Long? = null,
    val averageWatchSeconds: Double? = null,
    val subscriberDelta: Long? = null,
) {
    init {
        require(views == null || views >= 0)
        require(watchSeconds == null || watchSeconds >= 0)
        require(averageWatchSeconds == null || (averageWatchSeconds.isFinite() && averageWatchSeconds >= 0.0))
    }

    override fun toString() = "DailyPerformance(channelId=$channelId, videoId=$videoId, day=$day)"
}
