package foundry.domainlayer.provider.adapter.out.metrics

import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderUnavailableException
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.global.metrics.CallOperation.COLLECT
import foundry.global.metrics.CallOperation.FIND
import foundry.global.metrics.CallOperation.POLL
import foundry.global.metrics.CallOperation.SUBMIT
import foundry.global.metrics.CallOutcome
import foundry.global.metrics.CallTarget
import foundry.global.metrics.ExternalCallMetrics

/** [ProviderPort.prepare] 는 외부 호출이 아니라 재지 않는다. */
class MeteredProvider(
    val provider: ProviderPort,
    private val target: CallTarget,
    private val calls: ExternalCallMetrics,
) : ProviderPort by provider {
    init {
        calls.register(target, listOf(CallOutcome.OK, CallOutcome.REJECTED, CallOutcome.LOST), SUBMIT)
        calls.register(
            target, listOf(CallOutcome.OK, CallOutcome.UNAVAILABLE, CallOutcome.NOT_FOUND, CallOutcome.ERROR), POLL, COLLECT, FIND,
        )
    }

    override fun submit(prepared: PreparedRequest) = calls.timed(target, SUBMIT, ::submitOutcome) { provider.submit(prepared) }

    override fun poll(ref: ProviderRequestRef) = calls.timed(target, POLL, ::queryOutcome) { provider.poll(ref) }

    override fun collect(ref: ProviderRequestRef) = calls.timed(target, COLLECT, ::queryOutcome) { provider.collect(ref) }

    override fun find(requestKey: String) = calls.timed(target, FIND, ::queryOutcome) { provider.find(requestKey) }
}

/** [ProviderRejectedException] 만 접수되지 않은 것이 확실하고 나머지는 모두 결과를 모른다([ProviderPort]). */
private fun submitOutcome(failure: Throwable) =
    if (failure is ProviderRejectedException) CallOutcome.REJECTED else CallOutcome.LOST

private fun queryOutcome(failure: Throwable) = when (failure) {
    is ProviderUnavailableException -> CallOutcome.UNAVAILABLE
    is UnknownProviderRequestException -> CallOutcome.NOT_FOUND
    else -> CallOutcome.ERROR
}
