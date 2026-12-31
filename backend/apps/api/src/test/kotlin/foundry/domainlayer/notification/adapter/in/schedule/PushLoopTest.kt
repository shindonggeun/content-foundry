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
        val loop = PushLoop(dispatcher, Duration.ofMillis(10), {}, {})
        loop.start()
        assertTrue(rounds.await(10, TimeUnit.SECONDS))
        assertTrue(loop.isRunning)
        loop.stop()
        assertFalse(loop.isRunning)
    }
    /** 멈춘 제작을 찾는 쿼리가 계속 실패해도 푸시와 정리는 이어진다. */
    @Test
    fun `a failing scan ends neither the pushes nor the cleanup`() {
        val (pushes, scans, cleanups) = List(3) { CountDownLatch(3) }
        val memory = MemoryPushStore(TestDevice.random().target("https://push.example.invalid/a"), "key")
        val store = object : PushStore by memory {
            override fun claimNext(token: UUID, ttl: Duration): ClaimedDelivery? = null.also { pushes.countDown() }
        }
        val dispatcher = PushDispatcher(store, { _, _, _ -> error("보낼 것이 없다") }, "key", Duration.ofSeconds(60))
        val often = Duration.ofMillis(10)
        val scan = {
            scans.countDown()
            error("database is down")
        }
        val loop = PushLoop(dispatcher, often, scan, cleanups::countDown, stopInterval = often, purgeInterval = often)
        loop.start()
        listOf(scans, pushes, cleanups).forEach { assertTrue(it.await(10, TimeUnit.SECONDS)) }
        loop.stop()
    }
}
