package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.job.application.port.out.ProviderSubmissionGate
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderInput
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.global.transaction.requireNoTransaction
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** 두 번 다시 기다리면 앞의 작업이 한 실행에서 결과를 기다리는 5분을 넘긴다. 기본 간격이면 1분 안에 시도를 다 쓴다. */
private val SAME_INPUT_WAIT: Duration = Duration.ofMinutes(3)

/**
 * 작업의 한 번의 실행이 공급사에 낼 요청. 요청 키는 실행마다 하나다. toString 에 프롬프트가 나오지 않게 data class 가 아니다.
 *
 * @param exclusiveInput 결과를 여러 작업이 함께 쓰는 입력이다. 다른 작업의 같은 요청이 열려 있으면 보내지 않는다.
 *   기본은 막지 않는다. 같은 입력을 여러 번 묻는 작업도 있다
 */
class ProviderCall(
    val jobId: UUID, val generation: Int, val accountId: UUID, val input: ProviderInput, val exclusiveInput: Boolean = false,
) {
    val requestKey: String get() = "$jobId:$generation"
}

/** 공급사가 접수한 요청. */
data class OpenRequest(val requestId: UUID, val ref: ProviderRequestRef)

/** 이 작업이 낸 요청의 결과를 알 수 없어 새로 보내지 않았다. 사람이 대조해 닫아야 한다. */
class ProviderRequestUnresolvedException(requestId: UUID, cause: Throwable? = null) :
    RuntimeException("앞에 낸 요청의 결과를 확인하지 못했습니다: $requestId", cause)

/**
 * 작업 handler 가 공급사를 부르는 길. 예약과 제출 표시를 커밋한 뒤에만 보낸다. DB 트랜잭션 밖에서 부른다.
 *
 * 던진 예외를 handler 가 그대로 던지면 작업의 다음 상태가 정해진다. [RetryableJobException] 과 [PermanentJobException] 은
 * 이 실행이 보낸 요청이 남지 않은 것이 확실할 때만 던지고, 나머지는 모두 결과 불명이다. 앞 실행의 요청까지 보려면
 * [unreleasedRequest] 로 묻는다.
 */
@Service
@Profile("worker")
class ProviderCalls(
    private val ledger: BudgetLedger,
    private val provider: ProviderPort,
    private val pauses: ProviderSubmissionGate,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 예약하고 보낸다. 이 작업의 앞 요청이 끝나지 않았으면 보내지 않고 그 요청을 잇고,
     * 이미 값을 치른 같은 입력의 결과를 다시 받을 수 있으면 그것을 쓴다.
     *
     * @throws PermanentJobException 예산이 허락하지 않아 보내지 않았다
     * @throws RetryableJobException 제작이 정지됐거나, 공급사가 접수하지 않았거나, [ProviderCall.exclusiveInput] 인데 다른 작업의
     *   같은 요청이 열려 있다. 예약은 남지 않는다
     * @throws ProviderRequestUnresolvedException 앞 요청이 어떻게 됐는지 알 수 없다
     */
    fun submit(call: ProviderCall): OpenRequest {
        requireNoTransaction()
        val prepared = provider.prepare(ProviderRequest(call.requestKey, call.input, clock.instant()))
        val command = ReserveCommand(
            requestKey = call.requestKey,
            jobId = call.jobId,
            accountId = call.accountId,
            provider = prepared.provider,
            sourceMode = prepared.sourceMode,
            model = prepared.model,
            capability = call.input.capability,
            unit = prepared.unit,
            estimatedMax = prepared.estimatedMax,
            inputHash = prepared.inputHash,
            exclusiveInput = call.exclusiveInput,
        )
        return execute(prepared, command)
    }

    private fun execute(prepared: PreparedRequest, command: ReserveCommand): OpenRequest {
        var outcome: Result<Submission>? = null
        val reservation = pauses.withSubmission(
            command.jobId, command.provider,
            reserve = { allowed ->
                val decision = ledger.reserve(command, clock.instant())
                // 정지 중에도 Pending과 Paid는 이어 간다. 새 예약과 한도 알림은 함께 롤백한다.
                if (!allowed && (decision is Reservation.Held || decision is Reservation.Refused)) {
                    throw RetryableJobException("PRODUCTION_PAUSED")
                }
                if (decision is Reservation.Held && !ledger.markSubmitting(decision.request.id, clock.instant())) {
                    throw ProviderRequestUnresolvedException(decision.request.id)
                }
                decision
            },
            submit = { decision ->
                if (decision is Reservation.Held) outcome = runCatching { provider.submit(prepared) }
            },
        )
        return when (reservation) {
            is Reservation.Held -> record(reservation.request.id, checkNotNull(outcome))
            is Reservation.Pending -> resume(reservation.request, command)
            is Reservation.Paid -> {
                val paid = reservation.request
                // 묻는 사이에 다른 실행이 새 요청을 정산했다.
                if (command.replaces != null) throw ProviderRequestUnresolvedException(paid.id)
                if (paid.accountId == command.accountId) {
                    findPaid(paid)?.let { return it }
                } else if (paid.costSomething()) {
                    throw ProviderRequestUnresolvedException(paid.id)
                }
                // 앞 결과를 쓸 수 없을 때의 대체 예약도 정지 판정부터 다시 한다.
                execute(prepared, command.copy(replaces = paid.id))
            }
            is Reservation.InFlight -> {
                log.info("다른 작업의 같은 요청이 열려 있어 보내지 않습니다 jobId={} requestId={}", command.jobId, reservation.requestId)
                throw RetryableJobException("SAME_INPUT_REQUEST_OPEN", retryAfter = SAME_INPUT_WAIT)
            }
            is Reservation.Refused -> throw PermanentJobException("BUDGET_${reservation.reason}")
        }
    }

    /** 이 작업의 요청 중 접수되지 않은 것이 확인된 것을 뺀 하나. 끝나지 않은 것이 먼저다. */
    fun unreleasedRequest(jobId: UUID): BudgetRequest? = ledger.findUnreleasedRequest(jobId)

    /**
     * 한 번 묻는다. 끝났으면 결과를 받아 정산하고 돌려준다. 실패로 끝난 요청은 결과물이 비어 있다.
     * 아직이면 null 이다. 같은 실행에서 다시 묻는다. 이때 [RetryableJobException] 이나 [PermanentJobException] 을 던지지
     * 않는다. 보낸 요청이 남아 있다.
     *
     * 사용량을 모르면 결과는 돌려주지만 예약은 남는다.
     * 사람이 이미 다르게 닫은 요청이면 원장은 그대로 두고 결과만 돌려준다. 버리면 다시 사게 된다.
     */
    fun collect(open: OpenRequest): ProviderResult? {
        requireNoTransaction()
        if (provider.poll(open.ref) == ProviderStatus.ACCEPTED) return null
        val result = provider.collect(open.ref)
        ledger.settle(open.requestId, result.receipt, clock.instant())
        return result
    }

    private fun record(requestId: UUID, result: Result<Submission>): OpenRequest {
        val submission = try {
            result.getOrThrow()
        } catch (failure: ProviderRejectedException) {
            ledger.release(requestId, clock.instant())
            throw RetryableJobException("PROVIDER_REJECTED", failure.retryAfter, failure)
        } catch (failure: Throwable) {
            // 적지 못해도 제출 표시가 남아 다시 보내지 않는다
            runCatching { ledger.markUnknown(requestId) }.onFailure(failure::addSuppressed)
            throw failure
        }
        try {
            ledger.recordSubmission(requestId, submission.ref)
        } catch (failure: Throwable) {
            // 공급사가 요청 키로 찾아 주지 못하면 이 참조를 아는 곳은 여기뿐이다
            log.error("접수된 요청의 참조를 적지 못했습니다 requestId={} ref={}", requestId, submission.ref.value)
            throw failure
        }
        return OpenRequest(requestId, submission.ref)
    }

    /**
     * 끝나지 않은 앞 요청을 잇는다. 공급사에 기록이 없는 것만으로는 보내지 않았다고 판단하지 않는다.
     * 다른 계정의 요청은 묻지 않는다. 다른 공급사일 수 있어 답이 맞지 않는다.
     */
    private fun resume(request: BudgetRequest, command: ReserveCommand): OpenRequest {
        if (request.accountId != command.accountId || request.inputHash != command.inputHash ||
            request.state == RequestState.RESERVED
        ) {
            throw ProviderRequestUnresolvedException(request.id)
        }
        request.externalId?.let { return OpenRequest(request.id, ProviderRequestRef(it)) }
        val found = provider.find(request.requestKey)
        if (found == null) {
            ledger.markUnknown(request.id)
            throw ProviderRequestUnresolvedException(request.id)
        }
        ledger.recordSubmission(request.id, found.ref)
        return OpenRequest(request.id, found.ref)
    }

    /** 정산까지 끝난 앞 요청의 결과를 다시 받을 수 있으면 그 요청. 실패로 끝났거나 공급사가 모르면 null. */
    private fun findPaid(request: BudgetRequest): OpenRequest? {
        val ref = request.externalId?.let(::ProviderRequestRef) ?: provider.find(request.requestKey)?.ref ?: return null
        val status = try {
            provider.poll(ref)
        } catch (_: UnknownProviderRequestException) {
            return null
        }
        return if (status == ProviderStatus.FAILED) null else OpenRequest(request.id, ref)
    }
}

private fun BudgetRequest.costSomething() = listOfNotNull(actual, cashAmount).any { it.signum() > 0 }
