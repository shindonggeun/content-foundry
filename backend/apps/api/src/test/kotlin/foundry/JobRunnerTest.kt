package foundry

import foundry.application.job.AcceptedJob
import foundry.application.job.ExecutionSlots
import foundry.application.job.JobRunner
import foundry.application.job.JobType
import foundry.application.job.Lease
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** 실행 스레드, heartbeat, 결과 기록, 자리 반납의 순서. DB 조건은 JobCompletionPostgresTest 가 본다. */
class JobRunnerTest {
    private val job = accepted()

    /** [job] 의 것만 센다. */
    private val beats = AtomicInteger()
    private val completions = AtomicInteger()
    private val failures = CopyOnWriteArrayList<Throwable>()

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
        assertEquals(emptyList<Throwable>(), failures, "interrupt 로 생긴 예외는 업무 실패가 아니다")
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

    @Test
    fun `a failed job is recorded with its cause and stops its heartbeat`() {
        val failure = NotImplementedError("work failed")
        var heldSlot = false
        runner = runner(fail = { _, cause -> heldSlot = releases.get() == 0; failures.add(cause) })
        run(RecordingHandler { _, _ -> throw failure })
        assertEquals(listOf<Throwable>(failure), failures)
        assertTrue(heldSlot, "적은 뒤에 자리를 반납한다")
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
    fun `a completion that did not commit gives the slot back and is not recorded as a failure`(refused: Boolean) {
        runner = runner(succeed = { completions.incrementAndGet(); if (refused) false else error("connection lost") })
        run(RecordingHandler())
        assertEquals(1, completions.get())
        assertEquals(emptyList<Throwable>(), failures, "커밋됐는지 모르는 완료를 덮어쓰지 않는다")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a failure that did not commit gives the slot back`(refused: Boolean) {
        runner = runner(fail = { _, cause -> failures += cause; if (refused) false else error("connection lost") })
        run(RecordingHandler { _, _ -> error("work failed") })
        assertEquals(1, failures.size)
        assertEquals(0, completions.get())
    }

    /** 거절이 오지 않아도 만료를 안다. 하나뿐인 heartbeat 스레드가 막혀 있어도 같다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a lease that was not extended in time is lost`(stuck: Boolean) {
        val answer = CountDownLatch(1)
        runner = runner(
            heartbeat = {
                if (beats.incrementAndGet() > 1) if (stuck) answer.await() else error("database is down")
                true
            },
            ttl = 200,
        )
        var lost = false
        run(
            RecordingHandler { _, lease ->
                assertThrows(InterruptedException::class.java) { CountDownLatch(1).await() }
                lost = lease.lost
            },
        )
        assertTrue(lost)
        assertEquals(0, completions.get())
        answer.countDown()
    }

    @Test
    fun `a lease that keeps being extended does not expire`() {
        runner = runner(ttl = 1_500)
        var lost = true
        run(
            RecordingHandler { _, lease ->
                val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_000)
                while (!lease.lost && System.nanoTime() < end) Thread.onSpinWait()
                lost = lease.lost
            },
        )
        assertFalse(lost)
        assertEquals(1, completions.get())
    }

    /** DB 는 응답이 오기 전부터 lease 를 센다. 응답을 받은 때부터 세면 여기서는 만료되지 않는다. */
    @Test
    fun `the time a heartbeat takes counts against the lease`() {
        runner = runner(
            heartbeat = {
                val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)
                while (System.nanoTime() < end) Thread.onSpinWait()
                true
            },
            interval = 10,
            ttl = 130,
        )
        run(RecordingHandler { _, _ -> assertThrows(InterruptedException::class.java) { CountDownLatch(1).await() } })
        assertEquals(0, completions.get())
    }

    /** 완료가 먼저 커밋되면 뒤의 heartbeat 는 거절된다. 커밋하는 스레드를 interrupt 하면 안 된다. */
    @Test
    fun `a heartbeat refused while the job is being completed changes nothing`() {
        val beating = CountDownLatch(1)
        val completing = AtomicBoolean()
        lateinit var beatThread: Thread
        lateinit var given: Lease
        var interrupted = true
        runner = runner(
            heartbeat = {
                beats.incrementAndGet() == 1 || refuseWhen(completing) { beatThread = Thread.currentThread(); beating.countDown() }
            },
            succeed = {
                completing.set(true)
                awaitIdle(beatThread)
                interrupted = Thread.currentThread().isInterrupted
                completions.incrementAndGet()
                true
            },
        )
        run(RecordingHandler { _, lease -> given = lease; beating.await() })
        assertFalse(interrupted)
        assertFalse(given.lost)
        assertEquals(1, completions.get())
    }

    /** 막힌 heartbeat 는 완료와 자리 반납을 막지 않고, 뒤늦게 거절돼도 같은 스레드의 다음 작업을 건드리지 않는다. */
    @Test
    fun `a stuck heartbeat holds up neither the completion nor the next job`() {
        val stuck = CountDownLatch(1)
        val answered = AtomicBoolean()
        lateinit var beatThread: Thread
        lateinit var worker: Thread
        runner = runner(
            heartbeat = {
                it !== job || beats.incrementAndGet() == 1 ||
                    refuseWhen(answered) { beatThread = Thread.currentThread(); stuck.countDown() }
            },
            heartbeatThreads = 2,
        )
        run(RecordingHandler { _, _ -> worker = Thread.currentThread(); stuck.await() })
        assertEquals(1, completions.get())

        awaitIdle(worker)
        val done = CountDownLatch(1)
        var reused = false
        var interrupted = true
        val next = RecordingHandler { _, _ ->
            reused = Thread.currentThread() === worker
            answered.set(true)
            awaitIdle(beatThread)
            interrupted = Thread.currentThread().isInterrupted
            done.countDown()
        }
        runner.start(accepted(), next, checkNotNull(slots.tryReserve()))
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertTrue(reused)
        assertFalse(interrupted)
    }

    /** 끝난 작업의 heartbeat 가 스레드를 잡고 있으면 막힌 heartbeat 는 실행 중인 작업보다 많아진다. */
    @Test
    fun `expiry is noticed while heartbeats of finished jobs are stuck`() {
        val stuck = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val started = ConcurrentHashMap.newKeySet<UUID>()
        runner = runner(
            heartbeat = {
                if (!started.add(it.id)) { stuck.countDown(); answer.await() }
                true
            },
            ttl = 1_000,
            heartbeatThreads = 2,
        )
        run(RecordingHandler { _, _ -> stuck.await() })
        val interrupted = CountDownLatch(1)
        val next = RecordingHandler { _, _ ->
            assertThrows(InterruptedException::class.java) { CountDownLatch(1).await() }
            interrupted.countDown()
        }
        runner.start(accepted(), next, checkNotNull(slots.tryReserve()))
        assertTrue(interrupted.await(10, TimeUnit.SECONDS))
        answer.countDown()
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

    /** interrupt 를 삼키고 정상으로 돌아와도 일을 마친 것이 아니다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `closing interrupts a job that does not finish in time and drops its result`(swallowed: Boolean) {
        runner = runner(grace = 50)
        val running = CountDownLatch(1)
        val handler = RecordingHandler { _, _ ->
            running.countDown()
            try {
                CountDownLatch(1).await()
            } catch (interrupted: InterruptedException) {
                if (!swallowed) throw interrupted
            }
        }
        runner.start(job, handler, checkNotNull(slots.tryReserve()))
        assertTrue(running.await(10, TimeUnit.SECONDS))
        runner.close()
        awaitReleased()
        assertEquals(0, completions.get())
        assertEquals(emptyList<Throwable>(), failures)
    }

    /** [job] 이 아닌 작업의 heartbeat. */
    @Volatile
    private var otherBeat: () -> Unit = {}

    private fun runner(
        heartbeat: (AcceptedJob) -> Boolean = { if (it === job) beats.incrementAndGet() else otherBeat(); true },
        succeed: (AcceptedJob) -> Boolean = { if (it === job) completions.incrementAndGet(); true },
        fail: (AcceptedJob, Throwable) -> Boolean = { _, cause -> failures.add(cause) },
        interval: Long = 20,
        ttl: Long = 60_000,
        grace: Long = 10_000,
        heartbeatThreads: Int = 1,
    ) = JobRunner(
        heartbeat, succeed, fail, leaseTtl = Duration.ofMillis(ttl), heartbeatInterval = Duration.ofMillis(interval),
        shutdownGrace = Duration.ofMillis(grace), heartbeatThreads = heartbeatThreads,
    )

    /** DB 에서 막힌 heartbeat. [answered] 가 true 가 되면 거절한다. 기다리는 동안 [awaitIdle] 이 보는 상태는 RUNNABLE 이다. */
    private fun refuseWhen(answered: AtomicBoolean, blocked: () -> Unit): Boolean {
        blocked()
        while (!answered.get()) Thread.onSpinWait()
        return false
    }

    /** 스레드 풀의 [thread] 가 하던 일을 마치고 다음 일을 기다린다. */
    private fun awaitIdle(thread: Thread) {
        while (thread.state != Thread.State.WAITING && thread.state != Thread.State.TIMED_WAITING) Thread.onSpinWait()
    }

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
        UUID.randomUUID(), UUID.randomUUID(), JobType.DISCOVERY_RUN, generation = 1, attempt = 1, maxAttempts = 3, UUID.randomUUID(),
        "trace", emptyMap(), UUID.randomUUID(),
    )
}
