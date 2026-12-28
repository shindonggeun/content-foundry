package foundry.application.budget

import foundry.application.provider.Capability
import foundry.application.provider.ProviderRequestRef
import foundry.application.provider.SourceMode
import foundry.application.provider.UsageUnit
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** 공급사 요청의 상태. 앞의 셋은 한도를 잡고 있고, 뒤의 둘은 더 바뀌지 않는다. */
enum class RequestState {
    /** 한도만 잡았다. 보낸 적이 없다. */
    RESERVED,

    /** 보내기 직전에 적는다. 보냈을 수 있다. */
    SUBMITTED,

    /** 접수됐는지, 얼마를 썼는지 모른다. */
    UNKNOWN,

    /** 실제 사용량을 적었다. */
    SETTLED,

    /** 보내지 않았거나 접수되지 않은 것이 확실해 한도를 돌려줬다. */
    RELEASED,
}

/** 한도가 새 예약을 받지 않는 이유. 사람이 정책을 바꿔야 풀린다. */
enum class BlockReason {
    /** 예상 최대치보다 많이 썼거나, 닫은 뒤에 적은 것보다 많은 사용량이 왔다. */
    UNEXPECTED_USAGE,
    CASH_CHARGED,
    MANUAL,
}

class ProviderAccount(val id: UUID, val provider: String, val sourceMode: SourceMode, val enabled: Boolean)

/** [currency] 가 null 이면 현금이 들지 않는다. */
class ProviderPrice(val id: UUID, val currency: String?)

/** 한도 하나의 기간 하나. 기간이 바뀌면 새 행이 [appLimit] 과 [blockedReason] 을 이어받는다. */
class QuotaPool(
    val id: UUID,
    val accountId: UUID,
    val startsAt: Instant,
    val endsAt: Instant,
    val periodUnit: PeriodUnit,
    val anchorDay: Int,
    val zoneId: String,
    val appLimit: BigDecimal,
    val blockedReason: BlockReason?,
    val alertedPercent: Int,
    val version: Int,
) {
    /** 이 기간이 끝난 뒤의 [now] 가 속한 기간. 이어지지 않는 한도면 null. */
    fun periodAt(now: Instant): Period? = periodAt(periodUnit, anchorDay, ZoneId.of(zoneId), now)
}

/** 원장의 합. [reserved] 는 닫히지 않은 요청의 예상 최대치다. */
class PoolUsage(val reserved: BigDecimal, val settled: BigDecimal)

/** 공급사 화면에서 본 남은 양. [settledWatermark] 는 [observedAt] 까지 정산해 이미 반영된 사용량이다. */
class QuotaObservation(
    val id: UUID,
    val poolId: UUID,
    val providerRemaining: BigDecimal,
    val observedAt: Instant,
    val settledWatermark: BigDecimal,
)

/** [externalId] 는 공급사가 접수하며 준 참조다. 금액은 `==` 대신 compareTo 로 비교한다. */
class BudgetRequest(
    val id: UUID,
    val requestKey: String,
    val accountId: UUID,
    val model: String,
    val capability: Capability,
    val unit: UsageUnit,
    val estimatedMax: BigDecimal,
    val inputHash: String,
    val state: RequestState,
    val externalId: String?,
    val actual: BigDecimal?,
    val cashAmount: BigDecimal?,
    val cashCurrency: String?,
)

/**
 * 공급사 예산의 저장소. 한도와 원장을 바꾸는 트랜잭션은 [lockAccount] 부터 부른다.
 * [accountOf] 와 [findPool] 은 잠글 계정을 찾을 때 먼저 부를 수 있다. 요청과 한도의 계정은 바뀌지 않는다.
 */
interface BudgetStore {
    /** 트랜잭션이 끝날 때까지 계정을 잠그고 읽는다. */
    fun lockAccount(accountId: UUID): ProviderAccount?

    /** [at] 에 적용되는 가격. */
    fun findPrice(provider: String, model: String, capability: Capability, unit: UsageUnit, at: Instant): ProviderPrice?

    /** 단위가 [unit] 인 한도마다 [at] 전에 시작한 가장 늦은 기간. 없으면 아직 시작하지 않은 기간이다. */
    fun findPools(accountId: UUID, unit: UsageUnit, at: Instant): List<QuotaPool>

    fun findPool(poolId: UUID): QuotaPool?

    fun insertNextPeriod(previous: QuotaPool, period: Period, at: Instant): QuotaPool

    /** 같은 한도에 [poolId] 보다 늦은 기간이 있다. */
    fun hasLaterPeriod(poolId: UUID): Boolean

    fun usage(poolId: UUID): PoolUsage

    /** 상한이 바뀌면 사용률 경고를 처음부터 다시 센다. */
    fun updatePolicy(poolId: UUID, appLimit: BigDecimal, blockedReason: BlockReason?): QuotaPool

    fun raiseAlert(poolId: UUID, percent: Int)

    /** 요청이 예약한 한도를 막는다. 그 사이 시작한 다음 기간도 함께 막는다. */
    fun blockPools(requestId: UUID, reason: BlockReason)

    fun findLatestObservation(poolId: UUID): QuotaObservation?

    /** [observedAt] 까지 정산한 양을 함께 적는다. */
    fun insertObservation(poolId: UUID, remaining: BigDecimal, observedAt: Instant, at: Instant): QuotaObservation

    fun accountOf(requestId: UUID): UUID?

    /** 요청을 잠그고 읽는다. 제출 표시와 겹치면 그 결과를 읽는다. 아래 둘도 같다. */
    fun lockRequest(requestId: UUID): BudgetRequest?

    fun lockRequestByKey(requestKey: String): BudgetRequest?

    /** 작업의 끝나지 않은 요청. 없으면 가장 늦게 만든 요청이다. */
    fun lockLastRequest(jobId: UUID): BudgetRequest?

    /** 요청, [poolIds] 마다의 예약, 원장을 함께 넣는다. */
    fun insertRequest(command: ReserveCommand, priceId: UUID, poolIds: List<UUID>, at: Instant): BudgetRequest

    /** RESERVED 일 때만 SUBMITTED 로 바꾼다. 바꿨으면 true. */
    fun markSubmitting(requestId: UUID, at: Instant): Boolean

    /** 접수된 것을 적는다. 이미 닫힌 요청은 건드리지 않는다. */
    fun recordSubmission(requestId: UUID, ref: ProviderRequestRef)

    /** SUBMITTED 일 때만 UNKNOWN 으로 바꾼다. */
    fun markUnknown(requestId: UUID)

    /** 잠근 요청을 [state] 로 닫고, 예약한 한도마다 예약을 풀고 [actual] 을 더한 원장을 넣는다. */
    fun close(
        requestId: UUID, state: RequestState, actual: BigDecimal, cashAmount: BigDecimal?, cashCurrency: String?, at: Instant,
    )
}
