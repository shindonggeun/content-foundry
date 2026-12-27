package foundry

import foundry.application.job.ExecutionSlots
import foundry.support.concurrently
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 자리 수와 구독 멈춤 요청이 항상 함께 바뀐다. */
class ExecutionSlotsTest {
    private val requests = mutableListOf<String>()

    @Test
    fun `the last slot pauses and the first free slot resumes`() {
        val slots = ExecutionSlots(2).apply { attach({ requests += "pause" }, { requests += "resume" }) }
        val first = checkNotNull(slots.tryReserve())
        assertEquals(emptyList<String>(), requests)
        val second = checkNotNull(slots.tryReserve())
        assertEquals(listOf("pause"), requests)
        assertNull(slots.tryReserve())

        first.release()
        assertEquals(listOf("pause", "resume"), requests)
        second.release()
        assertEquals(listOf("pause", "resume"), requests, "이미 자리가 있으면 다시 부르지 않는다")
    }

    @Test
    fun `releasing twice gives back one slot`() {
        val slots = ExecutionSlots(1).apply { attach({ requests += "pause" }, { requests += "resume" }) }
        val slot = checkNotNull(slots.tryReserve())
        repeat(2) { slot.release() }
        assertNotNull(slots.tryReserve())
        assertNull(slots.tryReserve())
        slot.release()
        assertNull(slots.tryReserve(), "앞의 자리를 다시 반납해도 지금 쓰는 자리는 비지 않는다")
        assertEquals(listOf("pause", "resume", "pause"), requests)
    }

    /** 멈춤을 요청하는 도중에 다른 자리가 빈다. 재개가 먼저 적용되면 빈 자리를 두고 계속 멈춘다. */
    @Test
    fun `a slot freed while pausing resumes after the pause`() {
        var paused = false
        lateinit var releasing: Thread
        val slots = ExecutionSlots(2)
        val first = checkNotNull(slots.tryReserve())
        slots.attach(
            pause = {
                releasing = thread { first.release() }
                while (releasing.state !in setOf(Thread.State.BLOCKED, Thread.State.TERMINATED)) Thread.onSpinWait()
                paused = true
            },
            resume = { paused = false },
        )
        assertNotNull(slots.tryReserve())
        releasing.join(TimeUnit.SECONDS.toMillis(10))
        assertFalse(paused)
    }

    /** 앱처럼 한 스레드가 예약하고 여러 스레드가 반납한다. */
    @Test
    fun `pause requests always match the free slots`() {
        var paused = false
        val slots = ExecutionSlots(2).apply {
            attach({ check(!paused); paused = true }, { check(paused); paused = false })
        }
        val held = ConcurrentLinkedQueue<ExecutionSlots.Slot>()
        val left = concurrently(4) { index ->
            var reserved = 0
            repeat(20_000) {
                if (index > 0) held.poll()?.release()
                else slots.tryReserve()?.let { reserved++; held += it }
            }
            reserved
        }.first()
        assertFalse(left == 0)
        synchronized(slots) { assertEquals(held.size == 2, paused) }
        generateSequence { held.poll() }.forEach { it.release() }
        synchronized(slots) { assertFalse(paused) }
    }
}
