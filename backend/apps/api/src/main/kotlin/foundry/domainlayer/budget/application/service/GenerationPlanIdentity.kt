package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.service.GenerationBudgetDecision.Fits
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.GOOGLE_SPEECH
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.GOOGLE_VIDEO
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.OPENAI_IMAGE
import foundry.global.hash.stableHash
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** 호출자가 현재 적용되는 가격 행과 그 버전의 최대 차감량을 함께 제공한다. */
internal data class PlanPricing(
    val rates: PreviewRates,
    val videoVersion: UUID?,
    val imageVersion: UUID?,
    val speechVersion: UUID?,
)

internal data class GenerationPlanInput(
    val revisionId: UUID,
    val scenes: List<PreviewScene>,
    val mode: PreviewMode,
    val pricing: PlanPricing,
)

internal data class GenerationPlanIdentity(val subjectHash: String, val expiresAt: Instant)

internal enum class PlanApprovalCheck { MATCH, EXPIRED, UNAVAILABLE, STALE }

/** 승인 대상만 비교한다. 승인 권한 확인이나 원장 예약을 대신하지 않는다. */
@Service
internal class GenerationPlanIdentityService(private val preview: GenerationPlanPreview) {
    fun identify(input: GenerationPlanInput, now: Instant): GenerationPlanIdentity? {
        val scenes = input.scenes.toList()
        val (rates, videoVersion, imageVersion, speechVersion) = input.pricing
        val estimate = preview.estimate(input.mode, scenes, rates, now)
        val fits = estimate.decision as? Fits ?: return null
        if (now >= fits.expiresAt) return null

        val fields = buildList {
            add("generation-plan-v1")
            add(input.revisionId.toString())
            add(input.mode.name)
            add(fits.expiresAt.toString())
            add(scenes.size.toString())
            for (scene in scenes) {
                add(scene.spokenText)
                add(scene.videoSeconds?.toString() ?: "-")
            }
            if (estimate.videoSeconds > 0) {
                bind(GOOGLE_VIDEO, rates.video, videoVersion ?: return null, rates.usdPerVideoSecond, estimate.videoSeconds.toLong())
            }
            if (estimate.imageCount > 0) {
                bind(OPENAI_IMAGE, rates.image, imageVersion ?: return null, rates.usdPerImage, estimate.imageCount.toLong())
            }
            bind(GOOGLE_SPEECH, rates.speech, speechVersion ?: return null, BigDecimal.ONE, estimate.speechCharacters)
            // 같은 계정·단위의 추가 한도도 실제 판정 대상이다. 잔액은 매번 새로 판정한다.
            for (pool in fits.pools.sortedWith(compareBy({ it.accountId }, { it.unit.name }, { it.poolId }))) {
                add(pool.accountId.toString())
                add(pool.unit.name)
                add(pool.poolId.toString())
                add(pool.demand.canonical())
            }
        }
        return GenerationPlanIdentity(stableHash(*fields.toTypedArray()), fits.expiresAt)
    }

    fun check(approved: GenerationPlanIdentity, current: GenerationPlanInput, now: Instant): PlanApprovalCheck {
        if (now >= approved.expiresAt) return PlanApprovalCheck.EXPIRED
        val actual = identify(current, now) ?: return PlanApprovalCheck.UNAVAILABLE
        return if (actual == approved) PlanApprovalCheck.MATCH else PlanApprovalCheck.STALE
    }

    private fun MutableList<String>.bind(
        purpose: GenerationBudgetPurpose,
        quota: PreviewQuota,
        priceVersion: UUID,
        perUnit: BigDecimal,
        quantity: Long,
    ) {
        add(purpose.name)
        add(quota.accountId.toString())
        add(quota.poolId.toString())
        add(priceVersion.toString())
        add(perUnit.canonical())
        add(quantity.toString())
    }

    private fun BigDecimal.canonical() = stripTrailingZeros().toPlainString()
}
