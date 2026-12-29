package foundry.domainlayer.notification.application.service

import foundry.domainlayer.notification.application.port.out.ClaimedDelivery
import foundry.domainlayer.notification.application.port.out.PushGateway
import foundry.domainlayer.notification.application.port.out.PushMessage
import foundry.domainlayer.notification.application.port.out.PushOutcome
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.domain.model.DeliveryStatus
import foundry.domainlayer.notification.domain.model.NotificationKind
import org.slf4j.LoggerFactory
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 푸시를 한 건씩 보낸다. 트랜잭션 밖에서 부른다.
 *
 * 구독 주소와 키는 로그에 남기지 않는다. 어느 기기인지는 구독 ID 로 찾는다.
 */
class PushDispatcher(
    private val push: PushStore,
    private val gateway: PushGateway,
    private val serverKeyId: String,
    private val claimTtl: Duration,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 보낼 때가 된 것이 없으면 false. */
    fun dispatchNext(): Boolean {
        val claim = push.claimNext(UUID.randomUUID(), claimTtl) ?: return false
        when (val decision = decide(claim, serverKeyId, endOfQuiet(claim))) {
            is PushDecision.Send -> send(claim, decision.kind)
            is PushDecision.Finish -> claim.recorded(push.finish(claim, decision.status, decision.code))
            is PushDecision.Defer -> claim.recorded(push.deferUntil(claim, decision.until))
        }
        return true
    }

    private fun send(claim: ClaimedDelivery, kind: NotificationKind) {
        val ttl = Duration.between(claim.now, claim.expiresAt)
        when (val outcome = gateway.send(claim.target, PushMessage(claim.notificationId, kind), ttl)) {
            PushOutcome.Delivered -> claim.recorded(push.markSent(claim))
            PushOutcome.Gone -> {
                push.delete(claim.subscriptionId)
                log.info(
                    "끝난 구독을 지웠습니다 notification={} subscription={}", claim.notificationId, claim.subscriptionId,
                )
            }
            is PushOutcome.Rejected -> fail(claim, outcome.code)
            is PushOutcome.Retry -> {
                val backoff = BACKOFF.getOrNull(claim.attempt - 1) ?: return fail(claim, outcome.code)
                val delay = maxOf(backoff, minOf(outcome.after ?: Duration.ZERO, MAX_RETRY_AFTER))
                if (claim.recorded(push.retryLater(claim, delay, outcome.code))) {
                    log.warn(
                        "푸시를 보내지 못해 다시 시도합니다 notification={} subscription={} attempt={} code={}",
                        claim.notificationId, claim.subscriptionId, claim.attempt, outcome.code,
                    )
                }
            }
        }
    }

    private fun fail(claim: ClaimedDelivery, code: String) {
        if (claim.recorded(push.finish(claim, DeliveryStatus.FAILED, code))) {
            log.warn(
                "푸시를 포기합니다. 알림함에는 남습니다 notification={} subscription={} code={}",
                claim.notificationId, claim.subscriptionId, code,
            )
        }
    }

    /** [updated] 가 false 면 결과를 적지 못한 것이다. 다시 잡은 프로세스가 이어서 처리한다. */
    private fun ClaimedDelivery.recorded(updated: Boolean): Boolean {
        if (!updated) {
            log.warn(
                "전송 결과를 적지 못했습니다. 다른 프로세스가 다시 잡았거나 지워진 전송입니다 notification={} subscription={}",
                notificationId, subscriptionId,
            )
        }
        return updated
    }

    private fun endOfQuiet(claim: ClaimedDelivery): Instant? = try {
        claim.quietHours?.endOfQuiet(claim.now)
    } catch (_: DateTimeException) {
        log.warn(
            "조용한 시간의 시간대를 모릅니다. 바로 보냅니다 notification={} subscription={}",
            claim.notificationId, claim.subscriptionId,
        )
        null
    }
}

/** n번째 시도가 실패한 뒤 기다리는 시간. 표가 끝나면 그만둔다. 한 시간쯤의 회선 장애를 넘길 만큼 벌린다. */
private val BACKOFF = listOf(Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofHours(1))
private val MAX_ATTEMPTS = BACKOFF.size + 1
private val MAX_RETRY_AFTER = Duration.ofHours(1)

internal sealed interface PushDecision {
    data class Send(val kind: NotificationKind) : PushDecision

    data class Finish(val status: DeliveryStatus, val code: String) : PushDecision

    data class Defer(val until: Instant) : PushDecision
}

/** 앞의 조건이 우선한다. [quietUntil] 은 지금이 조용한 시간일 때 끝나는 시각이다. */
internal fun decide(claim: ClaimedDelivery, serverKeyId: String, quietUntil: Instant?): PushDecision = when {
    claim.now >= claim.expiresAt -> PushDecision.Finish(DeliveryStatus.EXPIRED, "TTL_PASSED")
    !claim.userEnabled -> skipped("USER_DISABLED")
    !claim.permitted -> skipped("NOT_PERMITTED")
    claim.kind == null -> skipped("UNKNOWN_KIND")
    claim.muted -> skipped("KIND_MUTED")
    claim.vapidKeyId != serverKeyId -> skipped("VAPID_KEY_MISMATCH")
    // 결과를 적지 못하고 죽기를 되풀이했다
    claim.attempt > MAX_ATTEMPTS -> PushDecision.Finish(DeliveryStatus.FAILED, "ATTEMPTS_EXHAUSTED")
    quietUntil == null -> PushDecision.Send(claim.kind)
    quietUntil >= claim.expiresAt -> PushDecision.Finish(DeliveryStatus.EXPIRED, "QUIET_HOURS")
    else -> PushDecision.Defer(quietUntil)
}

private fun skipped(code: String) = PushDecision.Finish(DeliveryStatus.SKIPPED, code)
