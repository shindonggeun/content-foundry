package foundry

import foundry.adapter.push.PushLoop
import foundry.application.notification.ClaimedDelivery
import foundry.application.notification.PushDispatcher
import foundry.application.notification.PushStore
import foundry.support.MemoryPushStore
import foundry.support.TestDevice
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PushLoopTest {
    /** DB 가 끊겼다 돌아와도 계속 돈다. */
    @Test
    fun `a failed round does not end the loop`() {
        val rounds = CountDownLatch(3)
        val memory = MemoryPushStore(TestDevice.random().target("https://push.example.invalid/a"), "key")
        val store = object : PushStore by memory {
            override fun claimNext(token: UUID, ttl: Duration): ClaimedDelivery? {
                rounds.countDown()
                error("database is down")
            }
        }
        val dispatcher = PushDispatcher(store, { _, _, _ -> error("보낼 것이 없다") }, "key", Duration.ofSeconds(60))
        val loop = PushLoop(dispatcher, Duration.ofMillis(10)) {}
        loop.start()
        assertTrue(rounds.await(10, TimeUnit.SECONDS))
        assertTrue(loop.isRunning)
        loop.stop()
        assertFalse(loop.isRunning)
    }
}
