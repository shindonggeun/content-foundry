package foundry.domainlayer.budget.application.service

import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.CashTotal
import foundry.domainlayer.budget.domain.model.PoolUsage
import foundry.domainlayer.budget.domain.model.ProviderAccount
import foundry.domainlayer.budget.domain.model.ProviderPrice
import foundry.domainlayer.budget.domain.model.QuotaObservation
import foundry.domainlayer.budget.domain.model.QuotaPool
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.LockedJob
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID

class PricedAccount(val account: ProviderAccount, val prices: List<ProviderPrice>)

/**
 * 한도 하나의 지금 값. [reserved] 는 결과를 기다리는 요청, [unknown] 은 결과를 모르는 요청의 예상 최대치이고 서로 겹치지 않는다.
 * [available] 이 null 이면 모른다는 뜻이고 0 이 아니다.
 */
class PoolBudget(
    val pool: QuotaPool,
    val reserved: BigDecimal,
    val unknown: BigDecimal,
    val settled: BigDecimal,
    val available: BigDecimal?,
    val observation: QuotaObservation?,
)

/** [cash] 는 현금을 알려 준 정산만 더한 값이고, 알려 주지 않은 정산은 [cashUnknown] 으로 센다. */
class AccountBudget(
    val account: ProviderAccount,
    val cash: List<CashTotal>,
    val cashUnknown: Int,
    val pools: List<PoolBudget>,
)

/** [unresolved] 는 오래된 것부터다. 다 담지 못했으면 [truncated] 가 true 다. */
class BudgetOverview(
    val asOf: Instant,
    val accounts: List<AccountBudget>,
    val unresolved: List<BudgetRequest>,
    val truncated: Boolean,
)

/** 이미 다르게 닫힌 요청이다. 트랜잭션을 되돌리는 데만 쓴다. */
private class ClosedDifferentlyException : RuntimeException()

/**
 * 관리자가 쓰는 예산의 조회와 변경. 채널에 속하지 않아 채널 역할은 보지 않는다. 한도를 풀거나 다시 살 수 있게 하는
 * 변경은 최근 2단계 인증도 요구한다.
 *
 * 자원이 있는지 알려 주지 않도록 관리자인지를 가장 먼저 본다. 잠그는 순서는 계정, 요청, 작업이다. 작업 행을 잡은 채
 * 예산을 부르는 코드는 만들지 않는다.
 */
@Service
class BudgetAdmin(
    private val store: BudgetStore,
    private val ledger: BudgetLedger,
    private val jobs: JobStore,
    private val requests: IdempotentRequests,
    private val recentMfa: RecentMfa,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** 여러 문장으로 읽으므로 한 시점의 값을 본다. 나뉘면 예약의 합과 요청 목록이 맞지 않을 수 있다. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun overview(actor: Actor): BudgetOverview {
        requireAdmin(actor)
        val now = clock.instant()
        val pools = store.findVisiblePools(now).groupBy { it.accountId }
        val unknown = store.unknownEstimates()
        val cash = store.cashTotals().groupBy { it.accountId }
        val accounts = store.findAccounts().map { account ->
            val (known, untold) = cash[account.id].orEmpty().partition { it.currency != null }
            AccountBudget(
                account,
                known,
                untold.sumOf { it.requests },
                pools[account.id].orEmpty().map { budgetOf(account, it, unknown, now) },
            )
        }
        val open = store.findOpenRequests(MAX_UNRESOLVED + 1)
        return BudgetOverview(now, accounts, open.take(MAX_UNRESOLVED), truncated = open.size > MAX_UNRESOLVED)
    }

    @Transactional(readOnly = true)
    fun accounts(actor: Actor): List<PricedAccount> {
        requireAdmin(actor)
        val prices = store.findPrices(clock.instant()).groupBy { it.provider }
        return store.findAccounts().map { PricedAccount(it, prices[it.provider].orEmpty()) }
    }

    /**
     * [respond] 는 관측과, 그 관측을 넣은 뒤에 더 예약할 수 있는 양을 받는다. 관측의 한도는 보낸 [poolId] 와 다를 수 있다
     * ([BudgetLedger.observe]).
     *
     * @throws ResourceNotFoundException [accountId] 의 한도가 아니다
     */
    @Transactional
    fun recordObservation(
        actor: Actor,
        accountId: UUID,
        poolId: UUID,
        providerRemaining: BigDecimal,
        observedAt: Instant,
        request: IdempotentRequest,
        traceId: String,
        respond: (QuotaObservation, available: BigDecimal?) -> StoredResponse,
    ): StoredResponse {
        requireAdmin(actor)
        return requests.run(RequestScope(actor.userId, channelId = null), request) {
            val account = store.lockAccountAndPool(poolId).first
            if (account.id != accountId) throw ResourceNotFoundException()
            val now = clock.instant()
            val seen = ledger.observe(poolId, providerRemaining, observedAt, now)
            record(
                actor, "QUOTA_OBSERVATION_RECORDED", "QUOTA_OBSERVATION", seen.id, traceId,
                "poolId" to seen.poolId, "providerRemaining" to seen.providerRemaining.plainText(),
                "observedAt" to seen.observedAt,
                // 다르면 이 관측이 새 기간을 열었다
                "requestedPoolId" to poolId.takeIf { it != seen.poolId },
            )
            val pool = checkNotNull(store.findPool(seen.poolId))
            respond(seen, availableNow(account, pool, store.usage(pool.id), seen, now))
        }
    }

    /**
     * 앱의 상한과 차단을 바꾼다. 현재 값과 같으면 아무것도 쓰지 않는다.
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 바뀌었거나 다음 기간이 시작했다
     */
    @Transactional
    fun changePolicy(
        session: Session, poolId: UUID, expectedVersion: Int, appLimit: BigDecimal, blocked: Boolean, traceId: String,
    ): PoolBudget {
        requireAdmin(session.actor)
        recentMfa.require(session.sessionId)
        val (account, before) = store.lockAccountAndPool(poolId)
        val after = ledger.changePolicy(poolId, expectedVersion, appLimit, blocked)
        if (after.version != before.version) {
            record(
                session.actor, "QUOTA_POOL_POLICY_CHANGED", "QUOTA_POOL", poolId, traceId,
                "fromAppLimit" to before.appLimit.plainText(), "toAppLimit" to after.appLimit.plainText(),
                "fromBlockedReason" to before.blockedReason, "toBlockedReason" to after.blockedReason,
            )
        }
        return budgetOf(account, after, store.unknownEstimates(), clock.instant())
    }

    /**
     * 결과가 정해지지 않은 요청을 사람이 확인한 영수증으로 닫는다. 이미 같은 값으로 닫혔으면 바꾸지 않고 답한다.
     * [confirmedNotAccepted] 는 보냈을 수 있는 요청이 접수되지 않은 것을 공급사에서 확인했다는 뜻이다.
     * 접수하며 준 참조가 적혀 있으면 그 확인은 틀린 것이라, 풀어서 다시 사지 않도록 해제를 받지 않는다.
     *
     * @param receipt 결과가 UNKNOWN 이 아닌 영수증
     * @throws ReceiptMismatchException 이 요청의 영수증이 아니다
     * @throws UnprocessableRequestException 아직 닫을 수 없거나 이미 다르게 닫혔다
     */
    fun reconcile(
        session: Session,
        requestId: UUID,
        receipt: UsageReceipt,
        confirmedNotAccepted: Boolean,
        request: IdempotentRequest,
        traceId: String,
        respond: (UsageOutcome, applied: Boolean) -> StoredResponse,
    ): StoredResponse {
        requireAdmin(session.actor)
        fun settle() = settle(session.actor, requestId, receipt, confirmedNotAccepted, traceId)
        try {
            return checkNotNull(
                transactions.execute {
                    recentMfa.require(session.sessionId)
                    requests.run(RequestScope(session.actor.userId, channelId = null), request) {
                        val settlement = settle()
                        if (settlement == Settlement.CONFLICT) throw ClosedDifferentlyException()
                        respond(receipt.outcome, settlement == Settlement.APPLIED)
                    }
                },
            )
        } catch (_: ClosedDifferentlyException) {
            // 거절은 멱등 기록을 남기지 않아 위의 트랜잭션을 되돌렸다. 더 큰 사용량의 차단과 알림은 남아야 하므로 따로 커밋한다.
            // 닫힌 요청은 다시 열리지 않아 결과가 같고, 커밋하지 못하면 거절 대신 5xx 라 다시 보내게 된다
            transactions.executeWithoutResult { settle() }
            throw UnprocessableRequestException(mapOf("receipt" to "이미 다른 값으로 닫힌 요청입니다"))
        }
    }

    private fun settle(
        actor: Actor, requestId: UUID, receipt: UsageReceipt, confirmedNotAccepted: Boolean, traceId: String,
    ): Settlement {
        val request = store.lockAccountAndRequest(requestId).second
        val refused = when {
            // 이미 닫힌 요청은 원장이 견준다
            request.state == RequestState.SETTLED || request.state == RequestState.RELEASED -> null
            request.jobId?.let(jobs::lock)?.maySend() == true ->
                "requestId" to "요청을 낸 작업이 실행 중이거나, 취소했지만 앞의 실행이 아직 끝나지 않았을 수 있습니다"
            receipt.outcome == UsageOutcome.RELEASED && request.externalId != null ->
                "confirmedNotAccepted" to "공급사가 접수한 기록이 있습니다. 쓴 것이 없으면 SETTLED 와 사용량 0 으로 닫습니다"
            receipt.outcome == UsageOutcome.RELEASED && request.state != RequestState.RESERVED && !confirmedNotAccepted ->
                "confirmedNotAccepted" to "보냈을 수 있는 요청입니다. 접수되지 않은 것을 확인해야 합니다"
            else -> null
        }
        if (refused != null) throw UnprocessableRequestException(mapOf(refused))
        val settlement = ledger.settle(requestId, receipt, clock.instant())
        if (settlement != Settlement.ALREADY_APPLIED) {
            record(
                actor, "PROVIDER_REQUEST_RECONCILED", "PROVIDER_REQUEST", requestId, traceId,
                "settlement" to settlement, "from" to request.state, "outcome" to receipt.outcome,
                "actual" to receipt.actual?.plainText(), "cashAmount" to receipt.cashAmount?.plainText(),
                "currency" to receipt.currency, "observedAt" to receipt.observedAt,
                "confirmedNotAccepted" to confirmedNotAccepted,
            )
        }
        return settlement
    }

    private fun budgetOf(account: ProviderAccount, pool: QuotaPool, unknown: Map<UUID, BigDecimal>, now: Instant): PoolBudget {
        val usage = store.usage(pool.id)
        val seen = store.findLatestObservation(pool.id)
        val unknownEstimate = unknown[pool.id] ?: BigDecimal.ZERO
        return PoolBudget(
            pool, usage.reserved - unknownEstimate, unknownEstimate, usage.settled,
            availableNow(account, pool, usage, seen, now), seen,
        )
    }

    /** 끝났거나 시작하지 않은 기간에는 예약하지 않는다. 다음 기간의 양은 그 기간을 열기 전에는 모른다. */
    private fun availableNow(
        account: ProviderAccount, pool: QuotaPool, usage: PoolUsage, seen: QuotaObservation?, now: Instant,
    ): BigDecimal? {
        if (now < pool.startsAt || now >= pool.endsAt) return null
        return available(account.sourceMode, pool.appLimit, usage, seen, now)?.max(BigDecimal.ZERO)
    }

    private fun requireAdmin(actor: Actor) {
        if (!actor.admin) throw ActionNotAllowedException()
    }

    /** 공급사의 참조(`external_id`)는 넣지 않는다. */
    private fun record(
        actor: Actor, action: String, entityType: String, entityId: UUID, traceId: String, vararg details: Pair<String, Any?>,
    ) = audit.record(
        AuditEvent(
            actor.userId, channelId = null, action, entityType, entityId, traceId,
            details.filter { it.second != null }.associate { (name, value) -> name to "$value" },
        ),
    )

    companion object {
        /** 한 번에 보여 주는 닫히지 않은 요청의 수. */
        const val MAX_UNRESOLVED = 100
    }
}

/**
 * 앞의 실행이 아직 요청을 보낼 수 있다. 취소한 작업은 앞의 lease 가 끝날 때까지다. `JobService.reconcile` 이
 * `REDISPATCH` 를 막는 것과 같은 기준이다.
 */
private fun LockedJob.maySend() = status == JobStatus.RUNNING ||
    ((status == JobStatus.NEEDS_RECONCILIATION || status == JobStatus.CANCELLED) && !due)
