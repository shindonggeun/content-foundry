package foundry

import foundry.adapter.recovery.JobRecoveryLoop
import foundry.adapter.recovery.RecoverySettings
import foundry.application.job.JobRecovery
import foundry.application.job.JobStore
import foundry.application.job.OutboxStore
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JobRecoveryLoopTest {
    /** 하나가 계속 실패해도 나머지를 막지 않고, DB 가 끊겼다 돌아와도 계속 돈다. */
    @Test
    fun `a failed round ends neither the loop nor the other scans`() {
        val rounds = listOf("releaseDueRetries", "reclaimExpired", "releaseWaiting").associateWith { CountDownLatch(3) }
        val jobs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(JobStore::class.java)) { _, method, _ ->
            rounds.getValue(method.name).countDown()
            error("database is down")
        } as JobStore
        val outbox = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OutboxStore::class.java)) { _, _, _ ->
            error("쓸 것이 없다")
        } as OutboxStore
        val interval = Duration.ofMillis(10)
        val loop = JobRecoveryLoop(JobRecovery(jobs, outbox, Duration.ZERO), RecoverySettings(interval, interval, Duration.ZERO))
        loop.start()
        rounds.forEach { (scan, latch) -> assertTrue(latch.await(10, TimeUnit.SECONDS), scan) }
        assertTrue(loop.isRunning)
        loop.stop()
        assertFalse(loop.isRunning)
    }
}
