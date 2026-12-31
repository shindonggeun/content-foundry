package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.domain.model.BlockReason
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.MAX_CHARACTERS_LIMIT
import foundry.domainlayer.budget.domain.model.PoolUsage
import foundry.domainlayer.budget.domain.model.ProviderAccount
import foundry.domainlayer.budget.domain.model.QuotaObservation
import foundry.domainlayer.budget.domain.model.QuotaPool
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.budget.domain.model.isStorable
import foundry.domainlayer.budget.domain.model.periodAt
import foundry.domainlayer.notification.application.service.NotificationRequests
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** 예약하지 않은 이유. ACCOUNT_MISMATCH 는 계정이 어댑터가 부르는 공급사나 방식의 것이 아니라는 뜻이다. */
enum class BudgetRefusal {
    ACCOUNT_MISMATCH, ACCOUNT_DISABLED, PRICE_UNKNOWN, CASH_NOT_ALLOWED, NO_POOL, POOL_BLOCKED, OBSERVATION_MISSING,
    OBSERVATION_STALE, EXHAUSTED,
}

/** 정산의 결과. CONFLICT 는 이미 다르게 닫힌 요청이라 요청과 원장을 바꾸지 않았다는 뜻이다. */
enum class Settlement { APPLIED, ALREADY_APPLIED, CONFLICT }

sealed interface Reservation {
    /** 이 요청 키의 예약이다. [BudgetLedger.markSubmitting] 이 true 일 때만 보낸다. */
    class Held(val request: BudgetRequest) : Reservation

    /** 이 작업의 앞 요청이 끝나지 않아 예약하지 않았다. */
    class Pending(val request: BudgetRequest) : Reservation

    /** 이 작업이 같은 입력으로 이미 정산한 요청이 있어 예약하지 않았다. */
    class Paid(val request: BudgetRequest) : Reservation

    /** 다른 작업이 같은 입력으로 낸 요청이 끝나지 않아 예약하지 않았다. [ReserveCommand.exclusiveInput] 일 때만 나온다. */
    class InFlight(val requestId: UUID) : Reservation

    /** 한도가 허락하지 않아 예약하지 않았다. */
    class Refused(val reason: BudgetRefusal) : Reservation
}

/** 같은 요청 키에 다른 계정, 모델, 기능, 단위, 입력이 왔다. */
class RequestKeyReusedException(requestId: UUID) : RuntimeException("요청 키를 다른 요청에 다시 썼습니다: $requestId")

/** 영수증이 이 요청의 것이 아니거나 적을 수 없는 값이다. [fields] 는 어긋난 항목이다. */
class ReceiptMismatchException(requestId: UUID, val fields: Set<String>) :
    RuntimeException("영수증이 요청과 맞지 않습니다: $requestId $fields")

/** 이보다 오래된 관측으로는 예약하지 않는다. 가장 짧은 초기화 주기가 하루다. */
internal val OBSERVATION_TTL = Duration.ofHours(24)

/** 공급사 쪽에 남은 양이 따로 있어, 사람이 본 값이 있어야 예약하는 방식. */
internal val OBSERVED_MODES = setOf(SourceMode.OFFICIAL_API, SourceMode.MANUAL_IMPORT)

/** 기록을 남기는 사용률. 남은 것이 없어 거절하면 [EXHAUSTED_PERCENT] 다. */
private val ALERT_PERCENTS = listOf(95, 80, 50)
private const val EXHAUSTED_PERCENT = 100

/** DB 와 영수증 계약이 받는 통화 */
private val CURRENCY = Regex("[A-Z]{3}")

/**
 * 공급사 예산의 예약과 정산. 메서드 하나가 트랜잭션 하나이고 외부를 부르지 않는다. 부르는 순서는 [ProviderCalls] 에 있다.
 *
 * 한도와 원장을 바꾸는 메서드는 계정부터 잠그고, 잠근 뒤에 읽은 값으로만 판단한다. 그래서 한 계정의 예약, 해제, 정산, 관측,
 * 정책 변경은 하나씩 끝난다. 제출을 적는 셋은 요청 행의 조건부 UPDATE 라 계정을 잠그지 않는다.
 */
@Service
@Transactional
class BudgetLedger(private val store: BudgetStore, private val notifications: NotificationRequests) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 단위가 같은 모든 한도에 [ReserveCommand.estimatedMax] 를 잡는다. 하나라도 모자라면 아무것도 잡지 않는다.
     * 앞 실행이 보내기 전에 멈춘 예약은 여기서 풀고 새로 잡는다.
     *
     * @throws RequestKeyReusedException 같은 키의 요청이 다른 내용이다
     */
    fun reserve(command: ReserveCommand, now: Instant): Reservation {
        val account = store.lockAccount(command.accountId) ?: throw ResourceNotFoundException()
        // 계정을 껐거나 한도가 끝났어도 이미 보낸 요청은 이어야 하므로 먼저 본다
        val previous = store.lockRequestByKey(command.requestKey) ?: store.lockLastRequest(command.jobId)
        if (previous != null) answerWith(previous, command, account, now)?.let { return it }
        // 한도보다 먼저 본다. 앞의 요청이 끝나면 새로 살 필요가 없어, 그 예약 때문에 한도가 모자라도 소진이 아니다
        if (command.exclusiveInput) {
            store.findOpenRequestOfAnotherJob(account.id, command.inputHash, command.jobId)
                ?.let { return Reservation.InFlight(it) }
        }

        if (!command.fits(account)) return Reservation.Refused(BudgetRefusal.ACCOUNT_MISMATCH)
        if (!account.enabled) return Reservation.Refused(BudgetRefusal.ACCOUNT_DISABLED)
        val price = store.findPrice(account.provider, command.model, command.capability, command.unit, now)
            ?: return Reservation.Refused(BudgetRefusal.PRICE_UNKNOWN)
        // 현금이 드는 요청을 예약하는 길은 아직 없다
        if (price.currency != null) return Reservation.Refused(BudgetRefusal.CASH_NOT_ALLOWED)

        val pools = store.findPools(account.id, command.unit, now)
            .map { currentPeriod(it, now) ?: return Reservation.Refused(BudgetRefusal.NO_POOL) }
        if (pools.isEmpty()) return Reservation.Refused(BudgetRefusal.NO_POOL)
        val used = pools.map { pool ->
            val usage = store.usage(pool.id)
            refusal(account, pool, usage, command.estimatedMax, now)?.let { return Reservation.Refused(it) }
            usage.settled + usage.reserved + command.estimatedMax
        }
        val request = store.insertRequest(command, price.id, pools.map { it.id }, now)
        pools.zip(used).forEach { (pool, amount) -> warnIfNearLimit(pool, amount) }
        return Reservation.Held(request)
    }

    /** 이 작업이 냈고 해제되지 않은 요청. 끝나지 않은 것이 먼저다. 잠그지 않으므로 다른 실행이 곧 바꿀 수 있다. */
    fun findUnreleasedRequest(jobId: UUID): BudgetRequest? = store.findUnreleasedRequest(jobId)

    /** 보내기 직전에 부르고, true 일 때만 보낸다. false 면 다른 실행이 보냈거나 예약이 풀렸다. */
    fun markSubmitting(requestId: UUID, now: Instant): Boolean = store.markSubmitting(requestId, now)

    /**
     * 공급사가 접수했다. 그 사이 닫힌 요청은 바꾸지 않는다. 접수되지 않았다고 보고 해제한 요청이면 다시 살 수 있으므로
     * 알리고, 참조를 아는 곳이 여기뿐이라 로그에 남긴다.
     */
    fun recordSubmission(requestId: UUID, ref: ProviderRequestRef) {
        if (store.recordSubmission(requestId, ref)) return
        if (store.lockRequest(requestId)?.state != RequestState.RELEASED) return
        log.error("해제한 요청이 접수됐습니다 requestId={} ref={}", requestId, ref.value)
        notifyOnce("provider-request:$requestId:accepted-late")
    }

    /** 접수됐는지 모른다. 예약은 그대로 둔다. 그 사이 닫힌 요청은 바꾸지 않는다. */
    fun markUnknown(requestId: UUID) = store.markUnknown(requestId)

    /** 접수되지 않은 것이 확실할 때만 부른다. */
    fun release(requestId: UUID, now: Instant): Settlement {
        val request = store.lockAccountAndRequest(requestId).second
        return when (request.state) {
            RequestState.RELEASED -> Settlement.ALREADY_APPLIED
            RequestState.SETTLED -> conflict(request)
            else -> close(request, now)
        }
    }

    /**
     * 영수증의 사용량을 예약한 기간에 적는다. 같은 영수증이 다시 오면 아무것도 바꾸지 않는다.
     * 예상보다 많이 썼거나 현금이 들었으면 사람이 볼 때까지 그 한도를 막는다. 닫은 뒤에 더 많이 썼다는 영수증이 와도 같다.
     *
     * @throws ReceiptMismatchException 이 요청의 영수증이 아니다. 예약은 그대로다
     */
    fun settle(requestId: UUID, receipt: UsageReceipt, now: Instant): Settlement {
        val (account, request) = store.lockAccountAndRequest(requestId)
        val mismatches = mismatches(account, request, receipt)
        if (mismatches.isNotEmpty()) throw ReceiptMismatchException(requestId, mismatches)
        val next = when (receipt.outcome) {
            UsageOutcome.SETTLED -> RequestState.SETTLED
            UsageOutcome.RELEASED -> RequestState.RELEASED
            UsageOutcome.UNKNOWN -> RequestState.UNKNOWN
        }
        return when {
            request.state == next && (next != RequestState.SETTLED || request.settledAs(receipt)) ->
                // 응답을 잃어 이미 UNKNOWN 인 요청의 영수증도 사용량을 모른다
                Settlement.ALREADY_APPLIED.also { if (next == RequestState.UNKNOWN) notifyUnknown(requestId) }
            request.state == RequestState.SETTLED || request.state == RequestState.RELEASED -> conflict(request, receipt)
            // 보낸 적이 없는 요청에는 해제만 맞는다
            request.state == RequestState.RESERVED && next != RequestState.RELEASED ->
                throw ReceiptMismatchException(requestId, setOf("outcome"))
            next == RequestState.UNKNOWN -> Settlement.APPLIED.also {
                store.markUnknown(requestId)
                // 작업은 결과를 받아 끝날 수 있어, 알리지 않으면 잡아 둔 한도를 아무도 모른다
                notifyUnknown(requestId)
            }
            next == RequestState.RELEASED -> close(request, now)
            else -> Settlement.APPLIED.also {
                val actual = checkNotNull(receipt.actual)
                store.close(requestId, next, actual, receipt.cashAmount, receipt.currency, now)
                blockIfUnexpected(request, actual, receipt.cashAmount)
            }
        }
    }

    /**
     * 공급사 화면에서 본 남은 양을 적는다. 고치지 않고 새로 넣는다. [poolId] 의 기간이 지났고 다음 기간이 아직 없으면
     * 지금 기간을 열어 거기에 적는다. 예약이 먼저 열면 그 예약은 관측이 없어 거절된다.
     *
     * @throws UnprocessableRequestException 지금 기간의 것이 아니거나 앞의 관측보다 늦지 않다
     */
    fun observe(poolId: UUID, providerRemaining: BigDecimal, observedAt: Instant, now: Instant): QuotaObservation {
        // DB 가 저장하는 정밀도다. 맞추지 않으면 같은 시각을 다시 보냈을 때 더 늦은 것으로 보인다
        val seenAt = observedAt.truncatedTo(ChronoUnit.MICROS)
        val named = store.lockAccountAndPool(poolId).second
        val pool = if (now < named.endsAt || store.hasLaterPeriod(poolId)) named else currentPeriod(named, now) ?: named
        val latest = store.findLatestObservation(pool.id)
        val problems = buildMap {
            if (!providerRemaining.isStorable()) put("providerRemaining", "저장할 수 없는 값입니다")
            when {
                now >= pool.endsAt -> put("poolId", "끝난 기간입니다")
                seenAt > now -> put("observedAt", "미래의 시각입니다")
                seenAt < pool.startsAt -> put("observedAt", "이 기간이 시작하기 전입니다")
                latest != null && seenAt <= latest.observedAt -> put("observedAt", "더 늦은 관측이 이미 있습니다")
            }
        }
        if (problems.isNotEmpty()) throw UnprocessableRequestException(problems)
        return store.insertObservation(pool.id, providerRemaining, seenAt, now)
    }

    /**
     * 앱의 상한과 차단을 바꾼다. 다음 기간이 이어받는다. 현재 값과 같으면 아무것도 쓰지 않는다.
     * @throws UnprocessableRequestException 저장할 수 없거나 CHARACTERS 한도의 상한을 넘는 값이다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 바뀌었거나 다음 기간이 시작했다
     */
    fun changePolicy(poolId: UUID, expectedVersion: Int, appLimit: BigDecimal, blocked: Boolean): QuotaPool {
        if (!appLimit.isStorable()) throw UnprocessableRequestException(mapOf("appLimit" to "저장할 수 없는 값입니다"))
        val pool = store.lockAccountAndPool(poolId).second
        if (pool.unit == UsageUnit.CHARACTERS && appLimit > MAX_CHARACTERS_LIMIT) {
            throw UnprocessableRequestException(mapOf("appLimit" to "글자 수 한도는 ${MAX_CHARACTERS_LIMIT.plainText()} 이하여야 합니다"))
        }
        // 지난 기간을 바꾸면 성공으로 보이지만 지금의 한도는 그대로다
        if (pool.version != expectedVersion || store.hasLaterPeriod(poolId)) throw VersionConflictException()
        val reason = if (blocked) pool.blockedReason ?: BlockReason.MANUAL else null
        if (pool.appLimit.compareTo(appLimit) == 0 && pool.blockedReason == reason) return pool
        return store.updatePolicy(poolId, appLimit, reason)
    }

    /** 앞 요청 때문에 예약하지 않으면 그 답, 새로 예약해도 되면 null. */
    private fun answerWith(
        previous: BudgetRequest, command: ReserveCommand, account: ProviderAccount, now: Instant,
    ): Reservation? {
        val sameKey = previous.requestKey == command.requestKey
        if (sameKey && !command.describes(previous, account)) throw RequestKeyReusedException(previous.id)
        return when {
            previous.state == RequestState.SUBMITTED || previous.state == RequestState.UNKNOWN ->
                Reservation.Pending(previous)
            previous.state == RequestState.SETTLED && previous.inputHash == command.inputHash &&
                previous.id != command.replaces -> Reservation.Paid(previous)
            sameKey -> Reservation.Held(previous)
            previous.state != RequestState.RESERVED -> null
            // 잠그지 않은 계정의 예약은 풀 수 없다
            previous.accountId != command.accountId -> Reservation.Pending(previous)
            else -> null.also { close(previous, now) }
        }
    }

    /**
     * 예상 최대치와 공급사는 아직 보내지 않은 요청에서만 비교한다. 다르면 잡은 것보다 많이 쓰거나 다른 곳에 보낸다.
     * 이미 보낸 요청은 어댑터가 바뀌어도 앞의 기록이 맞다.
     */
    private fun ReserveCommand.describes(request: BudgetRequest, account: ProviderAccount) =
        accountId == request.accountId && model == request.model && capability.name == request.capability &&
            unit == request.unit && inputHash == request.inputHash &&
            (request.state != RequestState.RESERVED || (sameAmount(estimatedMax, request.estimatedMax) && fits(account)))

    private fun ReserveCommand.fits(account: ProviderAccount) =
        provider == account.provider && sourceMode == account.sourceMode

    /** [pool] 의 한도에서 [now] 를 덮는 기간. 지났으면 만든다. 비어 있던 중간 기간은 만들지 않는다. */
    private fun currentPeriod(pool: QuotaPool, now: Instant): QuotaPool? {
        if (now < pool.endsAt) return pool.takeIf { it.startsAt <= now }
        return pool.periodAt(now)?.let { store.insertNextPeriod(pool, it, now) }
    }

    /**
     * [amount] 를 더 잡을 수 없는 이유. 알려야 하면 알림도 남긴다.
     * 던지지 않는 것은 롤백하면 알림과 경고 기록이 사라지기 때문이다.
     */
    private fun refusal(
        account: ProviderAccount, pool: QuotaPool, usage: PoolUsage, amount: BigDecimal, now: Instant,
    ): BudgetRefusal? {
        if (pool.blockedReason != null) return BudgetRefusal.POOL_BLOCKED
        val seen = store.findLatestObservation(pool.id)
        val available = available(account.sourceMode, pool.appLimit, usage, seen, now)
        if (available == null) {
            notifyOnce("quota-pool:${pool.id}:observation:${seen?.id}")
            return if (seen == null) BudgetRefusal.OBSERVATION_MISSING else BudgetRefusal.OBSERVATION_STALE
        }
        if (available >= amount) return null
        // 큰 요청 하나가 거절된 것은 소진이 아니다. 상한을 올린 뒤의 일은 새로 알리도록 버전을 넣는다
        val exhausted = available.signum() <= 0
        if (exhausted) raiseAlert(pool, EXHAUSTED_PERCENT)
        notifyOnce("quota-pool:${pool.id}:${pool.version}:${if (exhausted) "exhausted" else "short"}")
        return BudgetRefusal.EXHAUSTED
    }

    private fun warnIfNearLimit(pool: QuotaPool, used: BigDecimal) {
        val reached = ALERT_PERCENTS.firstOrNull { used * BigDecimal(100) >= pool.appLimit * BigDecimal(it) } ?: return
        raiseAlert(pool, reached)
    }

    private fun raiseAlert(pool: QuotaPool, percent: Int) {
        if (percent <= pool.alertedPercent) return
        store.raiseAlert(pool.id, percent)
        log.warn("한도 경고를 {}% 로 올렸습니다 poolId={}", percent, pool.id)
    }

    private fun mismatches(account: ProviderAccount, request: BudgetRequest, receipt: UsageReceipt): Set<String> = buildSet {
        if (receipt.requestKey != request.requestKey) add("requestKey")
        if (receipt.provider != account.provider) add("provider")
        if (receipt.sourceMode != account.sourceMode) add("sourceMode")
        if (receipt.capability.name != request.capability) add("capability")
        if (receipt.unit != request.unit) add("unit")
        if (receipt.estimatedMax.compareTo(request.estimatedMax) != 0) add("estimatedMax")
        if (receipt.actual?.isStorable() == false) add("actual")
        if (receipt.cashAmount?.isStorable() == false) add("cashAmount")
        if (receipt.currency?.matches(CURRENCY) == false) add("currency")
    }

    private fun BudgetRequest.settledAs(receipt: UsageReceipt) = sameAmount(actual, receipt.actual) &&
        sameAmount(cashAmount, receipt.cashAmount) && cashCurrency == receipt.currency

    /** 사용 없이 닫는다. */
    private fun close(request: BudgetRequest, now: Instant): Settlement {
        store.close(request.id, RequestState.RELEASED, BigDecimal.ZERO, cashAmount = null, cashCurrency = null, now)
        return Settlement.APPLIED
    }

    private fun conflict(request: BudgetRequest): Settlement {
        log.warn("이미 {} 로 닫힌 요청에 다른 정산이 왔습니다 requestId={}", request.state, request.id)
        return Settlement.CONFLICT
    }

    /**
     * 닫힌 요청과 원장은 그대로 둔다. 적은 것보다 많이 썼다는 영수증이면 그 한도를 막고 알린다.
     * 같은 양이 다시 와도 한 번만 막는다. 사람이 보고 푼 것을 재전송이 되돌리지 않는다. 알림이 보관 기간을 지나
     * 지워진 뒤에 오면 다시 막는다.
     */
    private fun conflict(request: BudgetRequest, receipt: UsageReceipt): Settlement {
        val actual = receipt.actual ?: BigDecimal.ZERO
        val cash = receipt.cashAmount ?: BigDecimal.ZERO
        // 통화가 다르면 견줄 수 없어 적지 않은 것으로 본다
        val knownCash = request.cashAmount?.takeIf { request.cashCurrency == receipt.currency } ?: BigDecimal.ZERO
        val moreCash = cash > knownCash
        if (!moreCash && actual <= checkNotNull(request.actual)) return conflict(request)
        log.warn(
            "이미 {} 로 닫힌 요청에 더 큰 사용량이 왔습니다 requestId={} actual={} -> {} cash={} {} -> {} {}",
            request.state, request.id, request.actual, receipt.actual, request.cashAmount, request.cashCurrency,
            receipt.cashAmount, receipt.currency,
        )
        val amounts = listOf(actual, cash).joinToString(":") { it.plainText() }
        if (notifyOnce("provider-request:${request.id}:more:$amounts:${receipt.currency}")) {
            store.blockPools(request.id, if (moreCash) BlockReason.CASH_CHARGED else BlockReason.UNEXPECTED_USAGE)
        }
        return Settlement.CONFLICT
    }

    private fun blockIfUnexpected(request: BudgetRequest, actual: BigDecimal, cashAmount: BigDecimal?) {
        val reason = when {
            cashAmount?.signum() == 1 -> BlockReason.CASH_CHARGED
            actual > request.estimatedMax -> BlockReason.UNEXPECTED_USAGE
            else -> return
        }
        store.blockPools(request.id, reason)
        log.warn("예상과 다른 사용량이라 한도를 막았습니다 reason={} requestId={}", reason, request.id)
        notifyOnce("provider-request:${request.id}:blocked")
    }

    private fun notifyUnknown(requestId: UUID) = notifyOnce("provider-request:$requestId:unknown")

    /** 같은 [subject] 는 한 번만 알린다. 이미 알렸으면 false. */
    private fun notifyOnce(subject: String): Boolean =
        notifications.requestAccountWide(UUID.nameUUIDFromBytes(subject.toByteArray()), NotificationKind.QUOTA_OR_CREDIT)
}

/**
 * 한도에 더 잡을 수 있는 양. 예약의 거절과 화면이 함께 쓴다. 이미 넘겼으면 음수다.
 * 관측이 필요한 방식인데 [seen] 이 없거나 오래됐으면 알 수 없어 null 이다.
 */
internal fun available(
    mode: SourceMode, appLimit: BigDecimal, usage: PoolUsage, seen: QuotaObservation?, now: Instant,
): BigDecimal? {
    val withinLimit = appLimit - usage.settled - usage.reserved
    if (mode !in OBSERVED_MODES) return withinLimit
    if (seen == null || seen.observedAt < now - OBSERVATION_TTL) return null
    // 관측 전에 보내고 아직 정산하지 않은 요청은 두 번 빠질 수 있다. 다음 관측에서 풀린다
    val settledSince = usage.settled - seen.settledWatermark
    return minOf(withinLimit, seen.providerRemaining - settledSince - usage.reserved)
}

/** 계약의 10진 문자열. 지수와 뒤 0 이 없다. */
internal fun BigDecimal.plainText(): String = stripTrailingZeros().toPlainString()

private fun sameAmount(a: BigDecimal?, b: BigDecimal?) = if (a == null || b == null) a == b else a.compareTo(b) == 0
