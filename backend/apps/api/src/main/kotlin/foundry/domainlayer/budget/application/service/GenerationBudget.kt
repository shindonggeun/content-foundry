package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.QuotaPool
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.budget.domain.model.isStorable
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.hash.stableHash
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

        val accounts = store.lockAccounts(demands.map { it.accountId })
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

/**
 * 계획에서 지정한 기간의 한도와 작업별 요청. command.requestKey는 항목의 고정 키다.
 * 원장과 후속 처리에는 reserve 결과의 requestKey를 사용한다.
 */
internal data class PlanBudgetItem(val poolId: UUID, val command: ReserveCommand)

internal class PlanBudgetRefused(val reason: BudgetRefusal) : RuntimeException("계획 예약 거절: $reason")

internal class PlanReservationConflict : RuntimeException("기존 요청과 계획의 예약 항목이 일치하지 않습니다")

/** 승인 검사를 마친 계획의 예약만 담당한다. 거절도 예외로 전파해 앞 항목의 원장 기록까지 롤백한다. */
@Service
@Transactional
internal class GenerationBudgetReservation(private val store: BudgetStore, private val ledger: BudgetLedger) {
    fun reserve(items: List<PlanBudgetItem>, now: Instant): List<BudgetRequest> {
        val plan = items.toList()
        val commands = plan.map { it.command }
        require(commands.isNotEmpty() && commands.all { it.replaces == null })
        require(commands.distinctBy { it.requestKey }.size == commands.size)
        require(commands.distinctBy { it.jobId }.size == commands.size)

        val accounts = store.lockAccounts(commands.map { it.accountId })
        if (accounts.values.any { it == null }) throw PlanBudgetRefused(BudgetRefusal.ACCOUNT_MISMATCH)

        // 단건 원장은 같은 작업의 이전 예약을 해제할 수 있다. 일괄 요청은 전부 신규이거나 전부 재시도여야 한다.
        val bound = bindPools(plan, now)
        val existing = bound.sortedBy { it.jobId }.count { command ->
            val last = store.lockLastRequest(command.jobId) ?: return@count false
            if (last.requestKey != command.requestKey || last.state != RequestState.RESERVED) {
                throw PlanReservationConflict()
            }
            true
        }
        if (existing != 0 && existing != plan.size) throw PlanReservationConflict()

        return bound.map { command ->
            when (val result = ledger.reserve(command, now)) {
                is Reservation.Refused -> throw PlanBudgetRefused(result.reason)
                is Reservation.Pending, is Reservation.Paid, is Reservation.InFlight -> throw PlanReservationConflict()
                is Reservation.Held -> result.request.also {
                    if (it.jobId != command.jobId || it.state != RequestState.RESERVED) throw PlanReservationConflict()
                }
            }
        }
    }

    // 원장의 단건 재시도는 한도를 다시 잡지 않는다. 같은 작업이라도 기간·추가 한도·구성이
    // 바뀌면 기존 예약으로 인정하지 않도록 전체 묶음을 원장 키에 고정한다.
    private fun bindPools(plan: List<PlanBudgetItem>, now: Instant): List<ReserveCommand> {
        val lines = plan.map { (poolId, command) ->
            val pools = store.findPools(command.accountId, command.unit, now)
            if (pools.none { it.id == poolId } || pools.any { now < it.startsAt || now >= it.endsAt }) {
                throw PlanBudgetRefused(BudgetRefusal.NO_POOL)
            }
            stableHash(
                command.requestKey, poolId.toString(),
                *pools.map { it.id.toString() }.sorted().toTypedArray(),
            )
        }
        val batch = stableHash("plan-reservation-v1", *lines.sorted().toTypedArray())
        return plan.map { (_, command) ->
            command.copy(requestKey = "plan:" + stableHash(batch, command.requestKey))
        }
    }
}
