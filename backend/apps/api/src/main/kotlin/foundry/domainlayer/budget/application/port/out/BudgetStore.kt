package foundry.domainlayer.budget.application.port.out

import foundry.domainlayer.budget.domain.model.BlockReason
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.CashTotal
import foundry.domainlayer.budget.domain.model.Period
import foundry.domainlayer.budget.domain.model.PoolUsage
import foundry.domainlayer.budget.domain.model.ProviderAccount
import foundry.domainlayer.budget.domain.model.ProviderPrice
import foundry.domainlayer.budget.domain.model.QuotaObservation
import foundry.domainlayer.budget.domain.model.QuotaPool
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.UsageUnit
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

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

    /** 작업이 냈고 해제되지 않은 요청. 끝나지 않은 것이 먼저, 그다음 가장 늦게 만든 것이다. 잠그지 않는다. */
    fun findUnreleasedRequest(jobId: UUID): BudgetRequest?

    /** [jobId] 가 아닌 작업이 이 계정에 같은 입력으로 냈고 아직 끝나지 않은 요청. */
    fun findOpenRequestOfAnotherJob(accountId: UUID, inputHash: String, jobId: UUID): UUID?

    /** 요청, [poolIds] 마다의 예약, 원장을 함께 넣는다. */
    fun insertRequest(command: ReserveCommand, priceId: UUID, poolIds: List<UUID>, at: Instant): BudgetRequest

    /** RESERVED 일 때만 SUBMITTED 로 바꾼다. 바꿨으면 true. */
    fun markSubmitting(requestId: UUID, at: Instant): Boolean

    /** 접수된 것을 적는다. 이미 닫힌 요청은 건드리지 않고 false 다. */
    fun recordSubmission(requestId: UUID, ref: ProviderRequestRef): Boolean

    /** SUBMITTED 일 때만 UNKNOWN 으로 바꾼다. */
    fun markUnknown(requestId: UUID)

    /** 잠근 요청을 [state] 로 닫고, 예약한 한도마다 예약을 풀고 [actual] 을 더한 원장을 넣는다. */
    fun close(
        requestId: UUID, state: RequestState, actual: BigDecimal, cashAmount: BigDecimal?, cashCurrency: String?, at: Instant,
    )

    fun findAccounts(): List<ProviderAccount>

    /** 공급사, 모델, 기능, 단위마다 [findPrice] 가 [at] 에 고르는 가격. */
    fun findPrices(at: Instant): List<ProviderPrice>

    /** 모든 계정의 [findPools] 와, 닫히지 않은 요청이 예약한 지난 기간. */
    fun findVisiblePools(at: Instant): List<QuotaPool>

    /** 한도마다 UNKNOWN 인 요청이 예약한 양. 그런 요청이 없는 한도는 빠진다. */
    fun unknownEstimates(): Map<UUID, BigDecimal>

    fun cashTotals(): List<CashTotal>

    /** 닫히지 않은 요청. 오래된 것부터 [limit] 개까지다. */
    fun findOpenRequests(limit: Int): List<BudgetRequest>
}
