package foundry.domainlayer.budget.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.GOOGLE_SPEECH
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.GOOGLE_VIDEO
import foundry.domainlayer.budget.application.service.GenerationBudgetPurpose.OPENAI_IMAGE
import foundry.domainlayer.budget.domain.model.isStorable
import foundry.domainlayer.job.application.service.GenerationPlanRevision
import foundry.domainlayer.job.application.service.PlanRevision
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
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
internal class PreviewRates(
    private val videoQuota: PreviewQuota?,
    private val videoRate: BigDecimal?,
    private val imageQuota: PreviewQuota?,
    private val imageRate: BigDecimal?,
    val speech: PreviewQuota,
) {
    init {
        require(listOfNotNull(videoRate, imageRate).all { it.signum() > 0 && it.isStorable() }) {
            "초당·장당 크레딧은 원장에 기록 가능한 양수여야 합니다"
        }
    }

    // 사용하지 않는 용도는 설정이 없어도 된다. 없는 단가를 0원으로 계산하지 않는다.
    val video get() = checkNotNull(videoQuota)
    val image get() = checkNotNull(imageQuota)
    val usdPerVideoSecond get() = checkNotNull(videoRate)
    val usdPerImage get() = checkNotNull(imageRate)

    fun covers(seconds: Int, images: Int) =
        (seconds == 0 || (videoQuota != null && videoRate != null)) &&
            (images == 0 || (imageQuota != null && imageRate != null))

    fun copy(
        video: PreviewQuota? = videoQuota,
        usdPerVideoSecond: BigDecimal? = videoRate,
        image: PreviewQuota? = imageQuota,
        usdPerImage: BigDecimal? = imageRate,
        speech: PreviewQuota = this.speech,
    ) = PreviewRates(video, usdPerVideoSecond, image, usdPerImage, speech)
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
    fun compare(scenes: List<PreviewScene>, rates: PreviewRates, now: Instant): List<GenerationPlanEstimate> =
        PreviewMode.entries.map { estimate(it, scenes, rates, now) }

    fun estimate(mode: PreviewMode, scenes: List<PreviewScene>, rates: PreviewRates, now: Instant): GenerationPlanEstimate {
        require(scenes.size in 1..60) { "장면 수는 1~60개여야 합니다" }
        val withVideo = mode == PreviewMode.AI_VIDEO_INCLUDED
        val seconds = if (withVideo) scenes.sumOf { it.videoSeconds ?: 0 } else 0
        val count = scenes.count { !withVideo || it.videoSeconds == null }
        val characters = scenes.sumOf { it.spokenText.codePointCount(0, it.spokenText.length).toLong() }
        if (!rates.covers(seconds, count)) {
            return GenerationPlanEstimate(
                mode, seconds, count, characters, GenerationBudgetDecision.Refused(GenerationBudgetRefusal.INVALID_DEMAND),
            )
        }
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

    private fun PreviewQuota.demand(purpose: GenerationBudgetPurpose, amount: BigDecimal) =
        GenerationBudgetDemand(purpose, accountId, poolId, amount)
}

internal class PreviewSources(
    val videoPoolId: UUID?,
    val imagePoolId: UUID?,
    val speechPoolId: UUID?,
    val videoPriceId: UUID?,
    val imagePriceId: UUID?,
    val speechPriceId: UUID?,
    val usdPerVideoSecond: BigDecimal?,
    val usdPerImage: BigDecimal?,
)

internal class PlanComparison(
    val revisionId: UUID,
    val contentVersion: Int,
    val scriptApprovalId: UUID,
    val selectedMode: PreviewMode?,
    val plans: List<PlanOption>,
)

internal class PlanOption(
    val mode: PreviewMode,
    val videoSeconds: Int,
    val imageCount: Int,
    val speechCharacters: Long,
    val videoCreditsUsd: String?,
    val imageCreditsUsd: String?,
    val refusal: String?,
    val planHash: String?,
    val expiresAt: Instant?,
)

/** 제작 승인이나 실행 권한을 발급하지 않는다. 멱등 응답 외에는 저장하지 않는다. */
@Service
@Profile("api")
internal class GenerationPlanQueries(
    private val revisions: GenerationPlanRevision,
    private val requests: IdempotentRequests,
    private val store: BudgetStore,
    private val estimates: GenerationPlanPreview,
    private val identities: GenerationPlanIdentityService,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Transactional
    fun preview(
        actor: Actor,
        revisionId: UUID,
        version: Int,
        request: IdempotentRequest,
        sources: PreviewSources,
        respond: (PlanComparison) -> StoredResponse,
    ): StoredResponse {
        val revision = revisions.read(actor, revisionId, version)
        return requests.run(RequestScope(actor.userId, revision.channelId), request) {
            val plans = compare(revisionId, revision, sources)
            val selected = revision.priority.firstNotNullOfOrNull { name ->
                plans.firstOrNull { it.mode.name == name && it.planHash != null }?.mode
            }
            respond(PlanComparison(revisionId, version, revision.target.approvalId, selected, plans))
        }
    }

    private fun compare(id: UUID, revision: PlanRevision, sources: PreviewSources): List<PlanOption> {
        val scenes = revision.scenes.map {
            val seconds = it.videoDurationMs?.takeIf { ms -> ms in 3000..15000 }?.let { ms -> (ms + 999) / 1000 }
            PreviewScene(it.narration, seconds)
        }
        val invalidVideo = revision.scenes.any { it.videoDurationMs != null && it.videoDurationMs !in 3000..15000 }
        fun quota(id: UUID?) = id?.let(store::findPool)?.let { PreviewQuota(it.accountId, it.id) }
        fun valid(rate: BigDecimal?) = rate?.takeIf { it.signum() > 0 && it.isStorable() }
        val video = quota(sources.videoPoolId)
        val image = quota(sources.imagePoolId)
        val speech = quota(sources.speechPoolId)
        val rates = speech?.let {
            PreviewRates(video, valid(sources.usdPerVideoSecond), image, valid(sources.usdPerImage), it)
        }
        // 두 안이 서로 다른 계정 조합을 쓰더라도 전체 잠금 순서는 고정한다.
        store.lockAccounts(listOfNotNull(video, image, speech).map { it.accountId })
        val now = clock.instant()
        val pricing = rates?.let { sources.pricing(it, now) }
        return PreviewMode.entries.map { mode ->
            val withVideo = mode == PreviewMode.AI_VIDEO_INCLUDED
            val seconds = if (withVideo) scenes.sumOf { it.videoSeconds ?: 0 } else 0
            val count = scenes.count { !withVideo || it.videoSeconds == null }
            if (pricing == null || !pricing.rates.covers(seconds, count) || (withVideo && invalidVideo)) {
                val reason = if (withVideo && (invalidVideo || seconds == 0)) "INVALID_DEMAND" else "CONFIGURATION_MISSING"
                PlanOption(
                    mode, seconds, count, scenes.sumOf { it.spokenText.codePointCount(0, it.spokenText.length).toLong() },
                    null, null, reason, null, null,
                )
            } else {
                option(GenerationPlanInput(id, scenes, mode, pricing), now)
            }
        }
    }

    private fun option(input: GenerationPlanInput, now: Instant): PlanOption {
        val rates = input.pricing.rates
        val estimate = estimates.estimate(input.mode, input.scenes, rates, now)
        val refused = estimate.decision as? GenerationBudgetDecision.Refused
        val identity = if (refused == null) identities.identify(input, now) else null
        return PlanOption(
            input.mode, estimate.videoSeconds, estimate.imageCount, estimate.speechCharacters,
            if (estimate.videoSeconds == 0) "0" else (rates.usdPerVideoSecond * estimate.videoSeconds.toBigDecimal()).plainText(),
            if (estimate.imageCount == 0) "0" else (rates.usdPerImage * estimate.imageCount.toBigDecimal()).plainText(),
            refused?.reason?.name ?: "PRICE_UNAVAILABLE".takeIf { identity == null },
            identity?.subjectHash, identity?.expiresAt,
        )
    }

    private fun PreviewSources.pricing(rates: PreviewRates, now: Instant): PlanPricing {
        val current = store.findPrices(now).associateBy { it.id }
        fun version(id: UUID?, purpose: GenerationBudgetPurpose, capability: String) = current[id]?.takeIf {
            it.provider == purpose.provider && it.unit == purpose.unit && it.capability == capability &&
                it.currency == null && it.pricePerUnit == null
        }?.id
        return PlanPricing(
            rates, version(videoPriceId, GOOGLE_VIDEO, "VIDEO"), version(imagePriceId, OPENAI_IMAGE, "IMAGE"),
            version(speechPriceId, GOOGLE_SPEECH, "SPEECH"),
        )
    }
}
