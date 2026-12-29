package foundry.domainlayer.notification.application.service

import foundry.domainlayer.notification.application.port.out.ClaimedDelivery
import foundry.domainlayer.notification.application.port.out.PushTarget
import foundry.domainlayer.notification.application.service.PushDecision.Defer
import foundry.domainlayer.notification.application.service.PushDecision.Finish
import foundry.domainlayer.notification.application.service.PushDecision.Send
import foundry.domainlayer.notification.domain.model.DeliveryStatus.EXPIRED
import foundry.domainlayer.notification.domain.model.DeliveryStatus.FAILED
import foundry.domainlayer.notification.domain.model.DeliveryStatus.SKIPPED
import foundry.domainlayer.notification.domain.model.NotificationKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** P3-10: 보내기 직전의 판정과 우선순위. */
class PushDecisionTest {
    private val now = Instant.parse("2026-12-27T00:00:00Z")
    private val expiresAt = now.plus(Duration.ofHours(24))

    @Test
    fun `push is sent when nothing stands in the way`() {
        val send = Send(NotificationKind.PUBLISHED)
        assertEquals(send, decide(claim(), KEY, null))
        assertEquals(send, decide(claim(attempt = 4), KEY, null), "네 번째까지 보낸다")
        assertEquals(send, decide(claim(now = expiresAt.minusMillis(1)), KEY, null))
    }

    @Test
    fun `quiet hours defer until they end but never past the expiry`() {
        val end = now.plus(Duration.ofHours(8))
        assertEquals(Defer(end), decide(claim(), KEY, end))
        assertEquals(Defer(expiresAt.minusMillis(1)), decide(claim(), KEY, expiresAt.minusMillis(1)))
        assertEquals(Finish(EXPIRED, "QUIET_HOURS"), decide(claim(), KEY, expiresAt))
    }

    /** 모든 이유가 함께 있을 때 앞에서부터 하나씩 없앤다. */
    @Test
    fun `earlier reasons win`() {
        val quietUntil = now.plus(Duration.ofHours(1))
        fun decided(
            now: Instant = this.now,
            enabled: Boolean = true,
            permitted: Boolean = true,
            muted: Boolean = false,
            key: String = KEY,
            attempt: Int = 1,
            kind: NotificationKind? = NotificationKind.PUBLISHED,
        ) = decide(claim(now, enabled, permitted, muted, key, attempt, kind), KEY, quietUntil)

        assertEquals(Finish(EXPIRED, "TTL_PASSED"), decided(expiresAt, false, false, true, OLD_KEY, 5, null))
        assertEquals(Finish(SKIPPED, "USER_DISABLED"), decided(now, false, false, true, OLD_KEY, 5, null))
        assertEquals(Finish(SKIPPED, "NOT_PERMITTED"), decided(now, true, false, true, OLD_KEY, 5, null))
        assertEquals(Finish(SKIPPED, "UNKNOWN_KIND"), decided(now, true, true, true, OLD_KEY, 5, null))
        assertEquals(Finish(SKIPPED, "KIND_MUTED"), decided(now, true, true, true, OLD_KEY, 5))
        assertEquals(Finish(SKIPPED, "VAPID_KEY_MISMATCH"), decided(now, true, true, false, OLD_KEY, 5))
        assertEquals(Finish(FAILED, "ATTEMPTS_EXHAUSTED"), decided(now, true, true, false, KEY, 5))
        assertEquals(Defer(quietUntil), decided())
    }

    private fun claim(
        now: Instant = this.now,
        enabled: Boolean = true,
        permitted: Boolean = true,
        muted: Boolean = false,
        key: String = KEY,
        attempt: Int = 1,
        kind: NotificationKind? = NotificationKind.PUBLISHED,
    ) = ClaimedDelivery(
        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), attempt, now, expiresAt, kind,
        PushTarget("https://push.example.invalid/a", "", ""), key, enabled, permitted, muted, quietHours = null,
    )

    private companion object {
        const val KEY = "current"
        const val OLD_KEY = "old"
    }
}
