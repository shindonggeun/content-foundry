package foundry.global.metrics

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import java.util.concurrent.TimeUnit

enum class CallTarget { PROVIDER_FAKE, STORAGE, WEB_PUSH }

enum class CallOperation { SUBMIT, POLL, COLLECT, FIND, PUT, PUT_IF_ABSENT, EXISTS, OPEN, DELETE, DELETE_UPLOADS, SEND }

enum class CallOutcome { OK, REJECTED, LOST, UNAVAILABLE, NOT_FOUND, ERROR }

/** 외부 호출의 시간과 결과. 요청 객체와 예외 메시지에는 프롬프트나 주소가 있어 어디에도 적지 않는다. */
class ExternalCallMetrics(private val registry: MeterRegistry) {
    /** 첫 실패부터 셀 수 있게 [operations] 에서 생길 수 있는 [outcomes] 의 미터를 모두 만든다. */
    fun register(target: CallTarget, outcomes: List<CallOutcome>, vararg operations: CallOperation) =
        operations.forEach { operation -> outcomes.forEach { timer(target, operation, it) } }

    /** 실패의 뜻은 포트마다 달라 부르는 쪽이 [outcomeOf] 로 정한다. */
    fun <T> timed(target: CallTarget, operation: CallOperation, outcomeOf: (Throwable) -> CallOutcome, call: () -> T): T =
        timedResult(target, operation, { CallOutcome.OK }, outcomeOf, call)

    fun <T> timedResult(
        target: CallTarget,
        operation: CallOperation,
        resultOf: (T) -> CallOutcome,
        outcomeOf: (Throwable) -> CallOutcome,
        call: () -> T,
    ): T {
        val started = System.nanoTime()
        var outcome = CallOutcome.OK
        try {
            return call().also { outcome = resultOf(it) }
        } catch (failure: Throwable) {
            outcome = outcomeOf(failure)
            throw failure
        } finally {
            val elapsed = System.nanoTime() - started
            recording { timer(target, operation, outcome).record(elapsed, TimeUnit.NANOSECONDS) }
        }
    }

    private fun timer(target: CallTarget, operation: CallOperation, outcome: CallOutcome) =
        Timer.builder("foundry.external.call")
            .tags("target", target.label, "operation", operation.label, "outcome", outcome.label)
            .serviceLevelObjectives(*BUCKETS).register(registry)

    private companion object {
        val BUCKETS = seconds(0.1, 0.5, 2.0, 10.0, 30.0, 120.0, 600.0)
    }
}
