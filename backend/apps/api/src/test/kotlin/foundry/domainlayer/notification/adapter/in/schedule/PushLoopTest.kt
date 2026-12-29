package foundry.domainlayer.notification.adapter.`in`.schedule

import foundry.domainlayer.notification.application.port.out.ClaimedDelivery
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.application.service.PushDispatcher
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
