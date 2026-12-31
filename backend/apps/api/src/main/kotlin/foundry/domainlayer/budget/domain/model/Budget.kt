package foundry.domainlayer.budget.domain.model

import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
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

/** [label] 은 같은 공급사의 계정을 구분하는 이름이다. */
class ProviderAccount(
    val id: UUID,
    val provider: String,
    val label: String,
    val sourceMode: SourceMode,
    val enabled: Boolean,
)

/** [pricePerUnit] 과 [currency] 가 null 이면 현금이 들지 않는다. [capability] 는 이 빌드가 모르는 값일 수 있다. */
class ProviderPrice(
    val id: UUID,
    val provider: String,
    val model: String,
    val capability: String,
    val unit: UsageUnit,
    val pricePerUnit: BigDecimal?,
    val currency: String?,
    val effectiveAt: Instant,
    val checkedAt: Instant,
    val sourceUrl: String?,
)

/**
 * CHARACTERS 한도에 둘 수 있는 가장 큰 앱 상한. DB 의 `quota_pools_characters_cap`(V33) 과 같다.
 * 공급사가 아니라 단위에 걸리므로, 더 큰 한도가 필요하면 새 migration 과 함께 올린다(ADR-073).
 */
internal val MAX_CHARACTERS_LIMIT = BigDecimal(500_000)

/** 한도 하나의 기간 하나. 기간이 바뀌면 새 행이 [appLimit] 과 [blockedReason] 을 이어받는다. */
class QuotaPool(
    val id: UUID,
    val accountId: UUID,
    val kind: String,
    val unit: UsageUnit,
    val periodKey: String,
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

    /** [now] 에 예약할 기간이 있다. 끝난 기간은 예약할 때 다음 기간을 연다. 아직 시작하지 않은 한도는 아니다. */
    fun reaches(now: Instant): Boolean = if (now < endsAt) startsAt <= now else periodAt(now) != null
}

/** 원장의 합. [reserved] 는 닫히지 않은 요청의 예상 최대치다. */
class PoolUsage(val reserved: BigDecimal, val settled: BigDecimal)

/** 한 계정이 정산한 요청의 현금 합. [currency] 가 null 이면 영수증이 현금을 알려 주지 않은 요청이고 [amount] 도 null 이다. */
class CashTotal(val accountId: UUID, val currency: String?, val amount: BigDecimal?, val requests: Int)

/** 공급사 화면에서 본 남은 양. [settledWatermark] 는 [observedAt] 까지 정산해 이미 반영된 사용량이다. */
class QuotaObservation(
    val id: UUID,
    val poolId: UUID,
    val providerRemaining: BigDecimal,
    val observedAt: Instant,
    val settledWatermark: BigDecimal,
)

/**
 * [jobId] 가 null 이면 작업이 낸 요청이 아니다. [capability] 는 이 빌드가 모르는 값일 수 있다.
 * [externalId] 는 공급사가 접수하며 준 참조다. 금액은 `==` 대신 compareTo 로 비교한다.
 */
class BudgetRequest(
    val id: UUID,
    val requestKey: String,
    val jobId: UUID?,
    val accountId: UUID,
    val model: String,
    val capability: String,
    val unit: UsageUnit,
    val estimatedMax: BigDecimal,
    val inputHash: String,
    val state: RequestState,
    val externalId: String?,
    val actual: BigDecimal?,
    val cashAmount: BigDecimal?,
    val cashCurrency: String?,
    val createdAt: Instant,
) {
    /** 공급사가 받았는지, 얼마를 썼는지 아직 정해지지 않았다. */
    val open: Boolean get() = state != RequestState.SETTLED && state != RequestState.RELEASED

    /** 한도나 현금을 썼다. 정산하기 전에는 false 다. */
    val costSomething: Boolean get() = listOfNotNull(actual, cashAmount).any { it.signum() > 0 }
}
