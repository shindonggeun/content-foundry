package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.application.service.GenerationBudgetDecision.Fits
import foundry.domainlayer.budget.application.service.GenerationBudgetDecision.Refused
import foundry.domainlayer.budget.domain.model.BlockReason
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.PoolUsage
import foundry.domainlayer.budget.domain.model.ProviderAccount
import foundry.domainlayer.budget.domain.model.QuotaObservation
import foundry.domainlayer.budget.domain.model.QuotaPool
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

internal class GenerationPlanPreviewTest {
    private val now = Instant.parse("2026-12-15T00:00:00Z")
    private val google = UUID(0, 1)
    private val openai = UUID(0, 2)
    private val video = PreviewQuota(google, UUID(0, 3))
    private val image = PreviewQuota(openai, UUID(0, 4))
    private val speech = PreviewQuota(google, UUID(0, 5))
    private val rates = PreviewRates(video, BigDecimal("0.07"), image, BigDecimal("0.053"), speech)
    private val scenes = listOf(PreviewScene("가 나", 3), PreviewScene("🌙", 12), PreviewScene("다"))

    private data class Balance(
        val quota: PreviewQuota,
        val unit: UsageUnit,
        val remaining: String?,
        val blocked: Boolean = false,
        val reserved: String = "0",
    )

    private val balances = listOf(
        Balance(video, UsageUnit.USD, "1.05"),
        Balance(image, UsageUnit.USD, "0.159"),
        Balance(speech, UsageUnit.CHARACTERS, "5"),
    )

    /** 실제 GenerationBudget을 호출하고 계정 잠금과 조회 외의 저장소 접근은 실패시킨다. */
    private fun preview(
        rows: List<Balance> = balances,
        enabled: Boolean = true,
        videoEnd: Instant = now.plusSeconds(600),
        input: List<PreviewScene> = scenes,
        at: Instant = now,
    ): List<GenerationPlanEstimate> = service(rows, enabled, videoEnd).compare(input, rates, at)

    private fun service(
        rows: List<Balance> = balances,
        enabled: Boolean = true,
        videoEnd: Instant = now.plusSeconds(600),
    ): GenerationPlanPreview {
        val store = object : BudgetStore by mock(BudgetStore::class.java, { call ->
            error("허용하지 않은 저장소 호출: " + call.method.name)
        }) {
            override fun lockAccount(accountId: UUID) = ProviderAccount(
                accountId, if (accountId == google) "GOOGLE" else "OPENAI", "test", SourceMode.OFFICIAL_API, enabled,
            )

            override fun findPools(accountId: UUID, unit: UsageUnit, at: Instant): List<QuotaPool> =
                rows.filter { it.quota.accountId == accountId && it.unit == unit }.map {
                    QuotaPool(
                        it.quota.poolId, accountId, "TEST", unit, "month", now.minusSeconds(1),
                        if (it.quota == video) videoEnd else now.plusSeconds(172800),
                        PeriodUnit.MONTH, 1, "UTC", BigDecimal("10000"),
                        BlockReason.MANUAL.takeIf { _ -> it.blocked }, 0, 1,
                    )
                }

            override fun findLatestObservation(poolId: UUID): QuotaObservation? =
                rows.single { it.quota.poolId == poolId }.remaining?.let {
                    QuotaObservation(UUID(0, 6), poolId, it.toBigDecimal(), now, BigDecimal.ZERO)
                }

            override fun usage(poolId: UUID) =
                PoolUsage(rows.single { it.quota.poolId == poolId }.reserved.toBigDecimal(), BigDecimal.ZERO)
        }
        return GenerationPlanPreview(GenerationBudget(store))
    }

    @Test
    fun `each alternative fits exactly with separate credits and unicode speech characters`() {
        val (mixed, still) = preview()
        assertEquals(PreviewMode.AI_VIDEO_INCLUDED, mixed.mode)
        assertEquals(PreviewMode.IMAGE_CENTRIC, still.mode)
        assertEquals(Triple(15, 1, 5L), Triple(mixed.videoSeconds, mixed.imageCount, mixed.speechCharacters))
        assertEquals(Triple(0, 3, 5L), Triple(still.videoSeconds, still.imageCount, still.speechCharacters))
        val first = mixed.decision as Fits
        val second = still.decision as Fits
        assertEquals(listOf(video.poolId, image.poolId, speech.poolId), first.pools.map { it.poolId })
        assertEquals(listOf("1.05", "0.053", "5"), first.pools.map { it.demand.plainText() })
        assertEquals(listOf("0.159", "5"), second.pools.map { it.demand.plainText() })
        assertEquals(now.plusSeconds(600), first.expiresAt)
        assertEquals(now.plus(OBSERVATION_TTL), second.expiresAt)
    }

    @Test
    fun `spare capacity cannot cover another account or unit and a refusal never selects an alternative`() {
        val (mixed, still) = preview(balances.map {
            if (it.quota == image) it.copy(reserved = "0.001") else it.copy(remaining = "9999")
        })
        assertEquals(PreviewMode.AI_VIDEO_INCLUDED, mixed.mode)
        assertEquals(GenerationBudgetRefusal.EXHAUSTED, (still.decision as Refused).reason)
        assertEquals(image.poolId, still.decision.poolId)
        assertEquals("0.158", still.decision.pools.single { it.poolId == image.poolId }.remaining!!.plainText())
        assertEquals("0.053", (mixed.decision as Fits).pools.first { it.poolId == image.poolId }.demand.plainText())

        val short = preview(balances.map { it.copy(remaining = if (it.quota == speech) "4" else "9999") })
        short.forEach { assertEquals(speech.poolId, (it.decision as Refused).poolId) }
    }

    @Test
    fun `unavailable video leaves image planning independent and unknown speech blocks both`() {
        val blocked = preview(balances.map { it.copy(blocked = it.quota == video) })
        assertEquals(GenerationBudgetRefusal.POOL_BLOCKED, (blocked.first().decision as Refused).reason)
        assertEquals(true, blocked.last().decision is Fits)
        preview(enabled = false).forEach {
            assertEquals(GenerationBudgetRefusal.ACCOUNT_DISABLED, (it.decision as Refused).reason)
        }
        preview(balances.map { if (it.quota == speech) it.copy(remaining = null) else it }).forEach {
            val refused = it.decision as Refused
            assertEquals(GenerationBudgetRefusal.OBSERVATION_MISSING, refused.reason)
            assertEquals(null, refused.pools.single { pool -> pool.poolId == speech.poolId }.remaining)
        }
    }

    @Test
    fun `seconds cannot substitute for video credit and zero demand needs no pool`() {
        val wrong = preview(balances.map { if (it.quota == video) it.copy(unit = UsageUnit.SECONDS) else it })
        assertEquals(GenerationBudgetRefusal.POOL_MISMATCH, (wrong.first().decision as Refused).reason)
        assertEquals(true, wrong.last().decision is Fits)
        val onlyVideo = preview(balances.filterNot { it.quota == image }, input = listOf(PreviewScene("가", 15)))
        assertEquals(listOf(video.poolId, speech.poolId), (onlyVideo.first().decision as Fits).pools.map { it.poolId })
        assertEquals(GenerationBudgetRefusal.POOL_MISMATCH, (onlyVideo.last().decision as Refused).reason)
        val onlyImages = preview(input = listOf(PreviewScene("가")))
        assertEquals(GenerationBudgetRefusal.INVALID_DEMAND, (onlyImages.first().decision as Refused).reason)
        assertEquals(true, onlyImages.last().decision is Fits)
    }

    @Test
    fun `the earliest expiry is exclusive for each alternative`() {
        val end = now.plusSeconds(600)
        assertEquals(true, preview(at = end.minusNanos(1)).first().decision is Fits)
        val (mixed, still) = preview(at = end)
        assertEquals(GenerationBudgetRefusal.POOL_INACTIVE, (mixed.decision as Refused).reason)
        assertEquals(true, still.decision is Fits)
        preview(videoEnd = now.plusSeconds(172800), at = now.plus(OBSERVATION_TTL)).forEach {
            assertEquals(GenerationBudgetRefusal.OBSERVATION_STALE, (it.decision as Refused).reason)
        }
    }

    @Test
    fun `scene and balance order do not change estimates or first refusal`() {
        assertEquals(preview(), preview(balances.reversed(), input = scenes.reversed()))
        val empty = balances.map { it.copy(remaining = "0") }
        val refused = preview(empty)
        assertEquals(refused, preview(empty.reversed(), input = scenes.reversed()))
        assertEquals(listOf(video.poolId, image.poolId), refused.map { (it.decision as Refused).poolId })
    }

    @Test
    fun `invalid inputs are never rounded or treated as free`() {
        assertThrows(IllegalArgumentException::class.java) { preview(input = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { PreviewScene(" ") }
        listOf(0, 2, 16).forEach { assertThrows(IllegalArgumentException::class.java) { PreviewScene("가", it) } }
        listOf("0", "-1", "0.0000000001").forEach {
            assertThrows(IllegalArgumentException::class.java) { rates.copy(usdPerImage = it.toBigDecimal()) }
        }
    }

    private val pricing = PlanPricing(rates, UUID(0, 11), UUID(0, 12), UUID(0, 13))
    private val input = GenerationPlanInput(UUID(0, 10), scenes, PreviewMode.AI_VIDEO_INCLUDED, pricing)
    private val identities = GenerationPlanIdentityService(service())

    @Test
    fun `v1 hash binds the chosen pool even when the same pools are checked`() {
        val approved = requireNotNull(identities.identify(input, now))
        assertEquals("85b8d81a962b4fc2ab9ec9a2f93849ae324acb636a3b09a7b1f8b0d785aec256", approved.subjectHash)
        val other = PreviewQuota(google, UUID(0, 7))
        val both = GenerationPlanIdentityService(service(balances + Balance(other, UsageUnit.USD, "2")))
        val first = requireNotNull(both.identify(input, now))
        val switched = input.copy(pricing = pricing.copy(rates = rates.copy(video = other)))
        assertEquals(PlanApprovalCheck.STALE, both.check(first, switched, now))
    }

    @Test
    fun `identity ignores decimal scale and pool order but checks remaining again`() {
        val extra = Balance(PreviewQuota(google, UUID(0, 7)), UsageUnit.USD, "2")
        val rows = balances + extra
        val first = GenerationPlanIdentityService(service(rows))
        val approved = requireNotNull(first.identify(input, now))
        val scaled = rates.copy(usdPerImage = BigDecimal("0.05300"), usdPerVideoSecond = BigDecimal("0.070"))
        val second = GenerationPlanIdentityService(service(listOf(extra.copy(remaining = "3")) + balances))
        assertEquals(PlanApprovalCheck.MATCH, second.check(approved, input.copy(pricing = pricing.copy(rates = scaled)), now))
        assertEquals(PlanApprovalCheck.STALE, identities.check(approved, input, now))
        for (amount in listOf(null, "1")) {
            val changed = GenerationPlanIdentityService(service(balances + extra.copy(remaining = amount)))
            assertEquals(null, changed.identify(input, now))
            assertEquals(PlanApprovalCheck.UNAVAILABLE, changed.check(approved, input, now))
        }
    }

    @Test
    fun `equal totals cannot reuse approval for another revision script order or mode`() {
        val approved = requireNotNull(identities.identify(input, now))
        listOf(
            input.copy(revisionId = UUID(0, 20)),
            input.copy(scenes = scenes.reversed()),
            input.copy(scenes = scenes.dropLast(1) + PreviewScene("라")),
            input.copy(scenes = listOf(PreviewScene("가 나", 4), PreviewScene("🌙", 11), PreviewScene("다"))),
            input.copy(mode = PreviewMode.IMAGE_CENTRIC),
        ).forEach { assertEquals(PlanApprovalCheck.STALE, identities.check(approved, it, now)) }
    }

    @Test
    fun `every used price version and credit rate binds independently`() {
        val approved = requireNotNull(identities.identify(input, now))
        val newer = UUID(0, 14)
        listOf(
            pricing.copy(videoVersion = newer),
            pricing.copy(imageVersion = newer),
            pricing.copy(speechVersion = newer),
            pricing.copy(rates = rates.copy(usdPerVideoSecond = BigDecimal("0.06"))),
            pricing.copy(rates = rates.copy(usdPerImage = BigDecimal("0.05"))),
        ).forEach {
            assertEquals(PlanApprovalCheck.STALE, identities.check(approved, input.copy(pricing = it), now))
        }
        listOf(pricing.copy(videoVersion = null), pricing.copy(imageVersion = null), pricing.copy(speechVersion = null))
            .forEach { assertEquals(PlanApprovalCheck.UNAVAILABLE, identities.check(approved, input.copy(pricing = it), now)) }
    }

    @Test
    fun `image plan does not require video pricing or inherit its expiry`() {
        val still = input.copy(mode = PreviewMode.IMAGE_CENTRIC)
        val approved = requireNotNull(identities.identify(still, now))
        assertEquals(now.plus(OBSERVATION_TTL), approved.expiresAt)
        val current = still.copy(pricing = pricing.copy(videoVersion = null))
        assertEquals(PlanApprovalCheck.MATCH, identities.check(approved, current, now.plusSeconds(700)))
        assertEquals(PlanApprovalCheck.EXPIRED, identities.check(approved, current, approved.expiresAt))
    }

    @Test
    fun `expiry is exclusive and refreshed quota cannot extend prior approval`() {
        val approved = requireNotNull(identities.identify(input, now))
        assertEquals(now.plusSeconds(600), approved.expiresAt)
        assertEquals(PlanApprovalCheck.MATCH, identities.check(approved, input, approved.expiresAt.minusNanos(1)))
        val refreshed = GenerationPlanIdentityService(service(videoEnd = now.plusSeconds(900)))
        assertEquals(PlanApprovalCheck.STALE, refreshed.check(approved, input, now))
        assertEquals(PlanApprovalCheck.EXPIRED, refreshed.check(approved, input, approved.expiresAt))
        assertEquals(PlanApprovalCheck.EXPIRED, refreshed.check(approved, input, approved.expiresAt.plusSeconds(1)))
        val extended = approved.copy(expiresAt = now.plusSeconds(900))
        assertEquals(PlanApprovalCheck.STALE, refreshed.check(extended, input, approved.expiresAt))
    }
}
