package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.QuotaPool
import foundry.domainlayer.budget.domain.model.isStorable
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

internal enum class GenerationBudgetPurpose(val provider: String, val unit: UsageUnit) {
    OPENAI_IMAGE("OPENAI", UsageUnit.USD),
    GOOGLE_VIDEO("GOOGLE", UsageUnit.USD),
    GOOGLE_SPEECH("GOOGLE", UsageUnit.CHARACTERS),
    YOUTUBE_UPLOAD("YOUTUBE", UsageUnit.QUOTA_UNITS),
    ;

    fun matchesPool(pool: QuotaPool): Boolean = pool.unit == unit && when (this) {
        OPENAI_IMAGE, GOOGLE_VIDEO -> pool.periodUnit == PeriodUnit.MONTH || pool.periodUnit == PeriodUnit.NONE
        GOOGLE_SPEECH -> pool.periodUnit == PeriodUnit.MONTH
        YOUTUBE_UPLOAD -> pool.periodUnit == PeriodUnit.DAY
    }
}

/** 한 계획의 예상 최대 사용량 한 줄. [poolId] 는 계획에 적은 기간의 한도다. */
internal data class GenerationBudgetDemand(
    val purpose: GenerationBudgetPurpose,
    val accountId: UUID,
    val poolId: UUID,
    val amount: BigDecimal,
)

/** [remaining] 은 이 계획의 사용량을 빼기 전의 잔액이다. 판단에 쓸 수 없으면 null 이다. */
internal data class GenerationBudgetPool(
    val poolId: UUID,
    val demand: BigDecimal,
    val remaining: BigDecimal?,
    val accountId: UUID,
    val unit: UsageUnit,
)

internal enum class GenerationBudgetRefusal {
    INVALID_DEMAND,
    ACCOUNT_MISMATCH,
    ACCOUNT_DISABLED,
    POOL_MISMATCH,
    POOL_INACTIVE,
    POOL_BLOCKED,
    OBSERVATION_MISSING,
    OBSERVATION_STALE,
    OBSERVATION_FUTURE,
    EXHAUSTED,
}

internal sealed interface GenerationBudgetDecision {
    /** 읽은 시점의 한도에 모두 맞는다. [expiresAt] 은 기간이나 관측이 끝나는 첫 시각이다. */
    data class Fits(val pools: List<GenerationBudgetPool>, val expiresAt: Instant) : GenerationBudgetDecision

    data class Refused(
        val reason: GenerationBudgetRefusal,
        val pools: List<GenerationBudgetPool> = emptyList(),
        val poolId: UUID? = null,
    ) : GenerationBudgetDecision
}

/** 계획 전체가 지금 한도에 맞는지 판단한다. 실제 요청은 별도로 예약해야 한다. */
@Service
@Transactional
internal class GenerationBudget(private val store: BudgetStore) {
    fun decide(demands: List<GenerationBudgetDemand>, now: Instant): GenerationBudgetDecision {
        if (demands.isEmpty() || demands.any { !it.isValid() }) {
            return GenerationBudgetDecision.Refused(GenerationBudgetRefusal.INVALID_DEMAND)
        }

        val accounts = demands.map { it.accountId }.distinct().sorted().associateWith(store::lockAccount)
        for (demand in demands) {
            val account = accounts[demand.accountId]
            if (account == null || account.provider != demand.purpose.provider ||
                account.sourceMode != SourceMode.OFFICIAL_API
            ) {
                return GenerationBudgetDecision.Refused(GenerationBudgetRefusal.ACCOUNT_MISMATCH, poolId = demand.poolId)
            }
            if (!account.enabled) {
                return GenerationBudgetDecision.Refused(GenerationBudgetRefusal.ACCOUNT_DISABLED, poolId = demand.poolId)
            }
        }

        val checks = mutableListOf<PoolCheck>()
        for ((key, lines) in demands.groupBy { it.accountId to it.purpose.unit }) {
            val (accountId, unit) = key
            val pools = store.findPools(accountId, unit, now)
            val byId = pools.associateBy { it.id }
            for (line in lines) {
                val pool = byId[line.poolId]
                if (pool == null || pool.accountId != accountId || !line.purpose.matchesPool(pool)) {
                    return GenerationBudgetDecision.Refused(GenerationBudgetRefusal.POOL_MISMATCH, poolId = line.poolId)
                }
            }

            // 원장과 같이 같은 단위의 모든 한도에서 계획의 합계를 확인한다.
            val total = lines.sumOf { it.amount }
            checks += pools.map { checkPool(it, total, now) }
        }

        val balances = checks.map { it.balance }
        val failed = checks.firstOrNull { it.refusal != null }
        if (failed != null) {
            return GenerationBudgetDecision.Refused(checkNotNull(failed.refusal), balances, failed.balance.poolId)
        }
        return GenerationBudgetDecision.Fits(balances, checks.minOf { checkNotNull(it.expiresAt) })
    }

    private fun checkPool(pool: QuotaPool, demand: BigDecimal, now: Instant): PoolCheck {
        val balance = GenerationBudgetPool(pool.id, demand, remaining = null, pool.accountId, pool.unit)
        fun refuse(reason: GenerationBudgetRefusal) = PoolCheck(balance, refusal = reason)

        if (now < pool.startsAt || now >= pool.endsAt) return refuse(GenerationBudgetRefusal.POOL_INACTIVE)
        if (pool.blockedReason != null) return refuse(GenerationBudgetRefusal.POOL_BLOCKED)
        val seen = store.findLatestObservation(pool.id) ?: return refuse(GenerationBudgetRefusal.OBSERVATION_MISSING)
        if (seen.observedAt > now) return refuse(GenerationBudgetRefusal.OBSERVATION_FUTURE)
        val expiresAt = minOf(pool.endsAt, seen.observedAt + OBSERVATION_TTL)
        if (seen.observedAt < pool.startsAt || now >= expiresAt) {
            return refuse(GenerationBudgetRefusal.OBSERVATION_STALE)
        }

        val remaining = checkNotNull(available(SourceMode.OFFICIAL_API, pool.appLimit, store.usage(pool.id), seen, now))
        return PoolCheck(
            balance.copy(remaining = remaining),
            expiresAt = expiresAt,
            refusal = GenerationBudgetRefusal.EXHAUSTED.takeIf { remaining < demand },
        )
    }

    private fun GenerationBudgetDemand.isValid(): Boolean =
        amount.signum() > 0 && amount.isStorable() &&
            (purpose.unit == UsageUnit.USD || amount.stripTrailingZeros().scale() <= 0)

    private data class PoolCheck(
        val balance: GenerationBudgetPool,
        val expiresAt: Instant? = null,
        val refusal: GenerationBudgetRefusal? = null,
    )
}
