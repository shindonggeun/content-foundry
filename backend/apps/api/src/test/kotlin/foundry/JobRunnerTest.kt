package foundry

import foundry.application.job.AcceptedJob
import foundry.application.job.ExecutionSlots
import foundry.application.job.JobRunner
import foundry.application.job.JobType
import foundry.support.RecordingHandler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** 실행 스레드, heartbeat, 자리 반납의 순서. DB 조건은 JobCompletionPostgresTest 가 본다. */
class JobRunnerTest {
    private val job = accepted()

    /** [job] 의 것만 센다. */
    private val beats = AtomicInteger()
    private val completions = AtomicInteger()

    /** 실행마다 새로 만든다. 자리가 하나라 반납하면 [released] 가 풀린다. */
    private val released = CountDownLatch(1)
    private val releases = AtomicInteger()
    private var interruptedAtRelease = false
    private val slots = ExecutionSlots(1).apply {
        attach({}) {
            interruptedAtRelease = Thread.currentThread().isInterrupted
            releases.incrementAndGet()
            released.countDown()
        }
    }
    private lateinit var runner: JobRunner

    @AfterEach
    fun close() = runner.close()

    @Test
    fun `a finished job is completed before its slot is given back`() {
        val steps = mutableListOf<String>()
        runner = runner(heartbeat = { steps += "heartbeat"; true }, succeed = { steps += "succeed"; true }, interval = 60_000)
        val slot = checkNotNull(slots.tryReserve())
        runner.start(job, RecordingHandler { _, _ -> steps += "run" }, slot)
        awaitReleased()
        assertEquals(listOf("heartbeat", "run", "succeed"), steps)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a job does not run unless its lease was extended first`(refused: Boolean) {
        val handler = RecordingHandler()
        runner = runner(heartbeat = { if (refused) false else error("database is down") })
        run(handler)
        assertEquals(0, handler.received.size)
        assertEquals(0, completions.get())
    }

    /** 대기 중인 호출은 interrupt 로 빠져나온다. */
    @Test
    fun `a lost lease interrupts the job and drops its result`() {
        var lost = false
        runner = runner(heartbeat = { beats.incrementAndGet() < 3 })
        run(
            RecordingHandler { _, lease ->
                assertThrows(InterruptedException::class.java) { CountDownLatch(1).await() }
                lost = lease.lost
                throw InterruptedException()
            },
        )
        assertTrue(lost)
        assertEquals(0, completions.get())
    }

    /** interrupt 를 보지 않는 반복 작업은 플래그로 빠져나온다. 정상으로 돌아와도 결과를 버린다. */
    @Test
    fun `a job that returns after losing its lease is not completed`() {
        runner = runner(heartbeat = { beats.incrementAndGet() < 3 })
        run(RecordingHandler { _, lease -> while (!lease.lost) Thread.onSpinWait() })
        assertEquals(0, completions.get())
        assertEquals(3, beats.get(), "잃은 뒤에는 보내지 않는다")
        assertFalse(interruptedAtRelease)
    }

    @Test
    fun `a failed heartbeat does not stop the job`() {
        val recovered = CountDownLatch(4)
        runner = runner(
            heartbeat = {
                recovered.countDown()
                check(beats.incrementAndGet() !in 2..3) { "database is down" }
                true
            },
        )
        var lost = true
        run(
            RecordingHandler { _, lease ->
                assertTrue(recovered.await(10, TimeUnit.SECONDS))
                lost = lease.lost
            },
        )
        assertFalse(lost)
        assertEquals(1, completions.get())
    }

    /** DB 는 RUNNING 으로 남고 heartbeat 가 멈춘다. */
    @Test
    fun `a failed job is not completed and stops its heartbeat`() {
        runner = runner()
        run(RecordingHandler { _, _ -> error("work failed") })
        assertEquals(0, completions.get())
        // 같은 heartbeat 스레드가 다음 작업의 것을 여러 번 보내는 동안 앞 작업의 것은 늘지 않는다
        val before = beats.get()
        val next = CountDownLatch(4)
        otherBeat = { next.countDown() }
        runner.start(accepted(), RecordingHandler { _, _ -> next.await() }, checkNotNull(slots.tryReserve()))
        assertTrue(next.await(10, TimeUnit.SECONDS))
        assertEquals(before, beats.get())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a completion that did not commit gives the slot back`(refused: Boolean) {
        runner = runner(succeed = { completions.incrementAndGet(); if (refused) false else error("connection lost") })
        run(RecordingHandler())
        assertEquals(1, completions.get())
    }

    /** 겹치면 끝난 작업의 heartbeat 가 거절돼, 완료를 커밋하는 스레드를 interrupt 한다. */
    @Test
    fun `no heartbeat is sent while the job is being completed`() {
        val beating = CountDownLatch(2)
        lateinit var beatThread: Thread
        var completing = false
        var overlapped = false
        runner = runner(
            heartbeat = {
                beatThread = Thread.currentThread()
                if (completing) overlapped = true
                beating.countDown()
                true
            },
            succeed = {
                completing = true
                // 다음 heartbeat 가 완료를 기다리며 멈출 때까지 커밋하지 않는다
                while (!overlapped && beatThread.state != Thread.State.BLOCKED) Thread.onSpinWait()
                true
            },
        )
        run(RecordingHandler { _, _ -> beating.await() })
        assertFalse(overlapped)
    }

    @Test
    fun `closing waits for the running job and keeps its lease`() {
        runner = runner()
        val running = CountDownLatch(1)
        val finish = CountDownLatch(1)
        runner.start(
            job, RecordingHandler { _, _ -> running.countDown(); finish.await() }, checkNotNull(slots.tryReserve()),
        )
        assertTrue(running.await(10, TimeUnit.SECONDS))
        val closing = thread { runner.close() }
        // 닫는 중에는 새 작업을 받지 않는다. 자리는 호출자가 반납한다
        val spare = checkNotNull(ExecutionSlots(1).tryReserve())
        val refused = generateSequence { runCatching { runner.start(accepted(), RecordingHandler(), spare) } }
            .firstNotNullOf { it.exceptionOrNull() }
        assertTrue(refused is RejectedExecutionException)
        val before = beats.get()
        while (beats.get() < before + 2) Thread.onSpinWait()
        assertTrue(closing.isAlive)
        finish.countDown()
        closing.join(TimeUnit.SECONDS.toMillis(10))
        assertFalse(closing.isAlive)
        assertEquals(1, completions.get())
        awaitReleased()
    }

    @Test
    fun `closing interrupts a job that does not finish in time`() {
        runner = runner(grace = 50)
        val running = CountDownLatch(1)
        val handler = RecordingHandler { _, _ -> running.countDown(); CountDownLatch(1).await() }
        runner.start(job, handler, checkNotNull(slots.tryReserve()))
        assertTrue(running.await(10, TimeUnit.SECONDS))
        runner.close()
        awaitReleased()
        assertEquals(0, completions.get())
    }

    /** [job] 이 아닌 작업의 heartbeat. */
    @Volatile
    private var otherBeat: () -> Unit = {}

    private fun runner(
        heartbeat: (AcceptedJob) -> Boolean = { if (it === job) beats.incrementAndGet() else otherBeat(); true },
        succeed: (AcceptedJob) -> Boolean = { if (it === job) completions.incrementAndGet(); true },
        interval: Long = 20,
        grace: Long = 10_000,
    ) = JobRunner(heartbeat, succeed, Duration.ofMillis(interval), Duration.ofMillis(grace), heartbeatThreads = 1)

    private fun run(handler: RecordingHandler) {
        runner.start(job, handler, checkNotNull(slots.tryReserve()))
        awaitReleased()
    }

    /** 자리가 한 번만 반납되고, 다음 작업이 바로 쓸 수 있다. */
    private fun awaitReleased() {
        assertTrue(released.await(10, TimeUnit.SECONDS))
        assertEquals(1, releases.get())
    }

    private fun accepted() = AcceptedJob(
        UUID.randomUUID(), UUID.randomUUID(), JobType.DISCOVERY_RUN, generation = 1, attempt = 1, UUID.randomUUID(),
        "trace", emptyMap(), UUID.randomUUID(),
    )
}
