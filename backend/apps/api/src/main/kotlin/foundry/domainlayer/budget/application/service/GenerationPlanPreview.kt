package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.GOOGLE_SPEECH
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.GOOGLE_VIDEO
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.OPENAI_IMAGE
import foundry.domainlayer.budget.domain.model.isStorable
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** 영상으로 만들 장면만 정수 초를 지정한다. 음성은 자막 대신 실제 읽을 문구로 센다. */
internal class PreviewScene(val spokenText: String, val videoSeconds: Int? = null) {
    init {
        require(spokenText.isNotBlank()) { "읽을 문구가 필요합니다" }
        require(videoSeconds == null || videoSeconds in 3..15) { "영상 장면은 3~15초여야 합니다" }
    }
}

internal data class PreviewQuota(val accountId: UUID, val poolId: UUID)

/** 한 번 생성할 때의 최대 크레딧 차감량. 현금 단가나 계정의 잔액이 아니다. */
internal data class PreviewRates(
    val video: PreviewQuota,
    val usdPerVideoSecond: BigDecimal,
    val image: PreviewQuota,
    val usdPerImage: BigDecimal,
    val speech: PreviewQuota,
) {
    init {
        require(listOf(usdPerVideoSecond, usdPerImage).all { it.signum() > 0 && it.isStorable() }) {
            "초당·장당 크레딧은 원장에 기록 가능한 양수여야 합니다"
        }
    }
}

internal enum class PreviewMode { AI_VIDEO_INCLUDED, IMAGE_CENTRIC }

internal data class GenerationPlanEstimate(
    val mode: PreviewMode,
    val videoSeconds: Int,
    val imageCount: Int,
    val speechCharacters: Long,
    val decision: GenerationBudgetDecision,
)

/** 두 대안을 독립적으로 확인한다. 선택하거나 원장을 변경하지 않는다. */
@Service
internal class GenerationPlanPreview(private val budget: GenerationBudget) {
    fun compare(scenes: List<PreviewScene>, rates: PreviewRates, now: Instant): List<GenerationPlanEstimate> {
        require(scenes.size in 1..60) { "장면 수는 1~60개여야 합니다" }
        val videoSeconds = scenes.sumOf { it.videoSeconds ?: 0 }
        val images = scenes.count { it.videoSeconds == null }
        val characters = scenes.sumOf { it.spokenText.codePointCount(0, it.spokenText.length).toLong() }

        fun estimate(mode: PreviewMode, seconds: Int, count: Int): GenerationPlanEstimate {
            val demands = buildList {
                if (seconds > 0) add(rates.video.demand(GOOGLE_VIDEO, rates.usdPerVideoSecond * seconds.toBigDecimal()))
                if (count > 0) add(rates.image.demand(OPENAI_IMAGE, rates.usdPerImage * count.toBigDecimal()))
                add(rates.speech.demand(GOOGLE_SPEECH, characters.toBigDecimal()))
            }
            val decision = if (mode == PreviewMode.AI_VIDEO_INCLUDED && seconds == 0) {
                GenerationBudgetDecision.Refused(GenerationBudgetRefusal.INVALID_DEMAND)
            } else {
                budget.decide(demands, now)
            }
            return GenerationPlanEstimate(mode, seconds, count, characters, decision)
        }

        return listOf(
            estimate(PreviewMode.AI_VIDEO_INCLUDED, videoSeconds, images),
            estimate(PreviewMode.IMAGE_CENTRIC, 0, scenes.size),
        )
    }

    private fun PreviewQuota.demand(purpose: GenerationBudgetPurpose, amount: BigDecimal) =
        GenerationBudgetDemand(purpose, accountId, poolId, amount)
}
