package foundry.domainlayer.job.adapter.out.kafka

import foundry.domainlayer.job.application.port.out.ClaimedEvent
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.OutboxRelay
import foundry.domainlayer.job.domain.model.EventEnvelope
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OutboxRelayLoopTest {
    /** DB 가 끊겼다 돌아와도 relay 는 계속 돈다. */
    @Test
    fun `a failed round does not end the loop`() {
        val rounds = CountDownLatch(3)
        val outbox = object : OutboxStore {
            override fun append(topicSuffix: String, partitionKey: String, envelope: EventEnvelope) = Unit
            override fun markSent(token: UUID, eventIds: Collection<UUID>) = 0
            override fun claimDue(token: UUID, limit: Int, ttl: Duration): List<ClaimedEvent> {
                rounds.countDown()
                error("database is down")
            }
        }
        val settings = RelaySettings(Duration.ofMillis(10), 20, Duration.ofSeconds(60))
        val loop = OutboxRelayLoop(OutboxRelay(outbox, { _, _ -> emptySet() }, 20, settings.claimTtl), settings)
        loop.start()
        assertTrue(rounds.await(10, TimeUnit.SECONDS))
        assertTrue(loop.isRunning)
        loop.stop()
        assertFalse(loop.isRunning)
    }
}
