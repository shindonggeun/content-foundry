package foundry.domainlayer.notification.adapter.out.metrics

import foundry.domainlayer.notification.application.port.out.PushGateway
import foundry.domainlayer.notification.application.port.out.PushMessage
import foundry.domainlayer.notification.application.port.out.PushOutcome
import foundry.domainlayer.notification.application.port.out.PushTarget
import foundry.global.metrics.CallOperation.SEND
import foundry.global.metrics.CallOutcome
import foundry.global.metrics.CallTarget.WEB_PUSH
import foundry.global.metrics.ExternalCallMetrics
import java.time.Duration

class MeteredPushGateway(private val gateway: PushGateway, private val calls: ExternalCallMetrics) : PushGateway {
    init {
        calls.register(
            WEB_PUSH, listOf(CallOutcome.OK, CallOutcome.NOT_FOUND, CallOutcome.REJECTED, CallOutcome.UNAVAILABLE, CallOutcome.ERROR), SEND,
        )
    }

    override fun send(target: PushTarget, message: PushMessage, ttl: Duration): PushOutcome =
        calls.timedResult(WEB_PUSH, SEND, ::result, { CallOutcome.ERROR }) { gateway.send(target, message, ttl) }

    private fun result(outcome: PushOutcome) = when (outcome) {
        PushOutcome.Delivered -> CallOutcome.OK
        PushOutcome.Gone -> CallOutcome.NOT_FOUND
        is PushOutcome.Rejected -> CallOutcome.REJECTED
        is PushOutcome.Retry -> CallOutcome.UNAVAILABLE
    }
}
