package foundry.domainlayer.job.application.service

import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobStatus.FAILED
import foundry.domainlayer.job.domain.model.JobStatus.NEEDS_RECONCILIATION
import foundry.domainlayer.job.domain.model.JobStatus.READY
import foundry.domainlayer.job.domain.model.JobStatus.RETRY_WAIT
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.global.audit.AuditStore
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.StoredResponse
import foundry.support.Contracts
import foundry.support.RecordingHandler
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.concurrently
import foundry.support.count
import foundry.support.eventually
import foundry.support.randomKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** 사람이 하는 재시도, 취소, 대조와 worker 의 경합. P1-11 의 이전 generation 재처리와 감사, P1-13 */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class JobControlPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val service: JobService,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val recovery: JobRecovery,
    private val transactions: TransactionTemplate,
    private val dataSource: DataSource,
    private val jobs: JobStore,
    private val inbox: InboxStore,
    private val approvals: ScriptApprovals,
    private val pauses: ProductionPauseStore,
    private val outbox: OutboxStore,
    access: ChannelAccess,
    requests: IdempotentRequests,
    audit: AuditStore,
) {
    /** 작업의 종류를 외부 효과가 있는 것으로 다룬다. Spring 빈이 아니라 트랜잭션은 부르는 쪽이 연다. */
    private val external = JobService(access, requests, jobs, outbox, audit) { true }
    private val externalCompletion = JobCompletion(jobs, outbox, Duration.ofSeconds(60)) { true }

    /** 취소와 같은 작업을 다투는 쪽. [after], [generation], [outcome] 은 이쪽이 먼저 잡았을 때 남는 값이다. */
    enum class Rival(val after: JobStatus, val generation: Int, val outcome: String) {
        RECLAIM(READY, 2, "LEASE_EXPIRED"),
        DUE_SCAN(READY, 2, "RETRYABLE_ERROR"),
        RETRYABLE_FAILURE(RETRY_WAIT, 1, "RETRYABLE_ERROR"),
        PERMANENT_FAILURE(FAILED, 1, "PERMANENT_ERROR"),
    }

    @BeforeEach
    fun reset() = workflow.reset()

    /** P1-13. 행을 잡아 둔 채 둘을 정한 순서로 기다리게 한다. 잠그기 전에 읽은 상태로 판정하면 뒤의 쪽이 앞의 결과를 덮는다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `only the first of a cancellation and a completion is applied`(cancelFirst: Boolean) {
        val job = workflow.startRun()
        val running = accept(job)
        val cancelling = Callable { runCatching { cancel(job) }.exceptionOrNull() }
        val completing = Callable { completion.succeed(running) }
        Executors.newFixedThreadPool(2).use { pool ->
            val (cancelled, completed) = workflow.whileLocked(job.id) { holder ->
                if (cancelFirst) {
                    val cancelled = pool.submit(cancelling).also { workflow.awaitBlocked(holder, 1) }
                    cancelled to pool.submit(completing).also { workflow.awaitBlocked(holder, 2) }
                } else {
                    val completed = pool.submit(completing).also { workflow.awaitBlocked(holder, 1) }
                    pool.submit(cancelling).also { workflow.awaitBlocked(holder, 2) } to completed
                }
            }
            assertEquals(!cancelFirst, completed.get(10, TimeUnit.SECONDS))
            val refused = cancelled.get(10, TimeUnit.SECONDS)
            if (cancelFirst) assertEquals(null, refused) else assertInstanceOf(JobStateConflictException::class.java, refused)
        }
        assertEndedOnce(job, running, cancelled = cancelFirst)
    }

    /** P1-13. 순서를 정하지 않는다. */
    @Test
    fun `a cancellation and a completion at once leave one of them`() = repeat(20) {
        val job = workflow.startRun()
        val running = accept(job)
        val (cancelled, completed) = concurrently(2) { index ->
            if (index == 0) runCatching { cancel(job) }.isSuccess else completion.succeed(running)
        }
        assertTrue(cancelled != completed)
        assertEndedOnce(job, running, cancelled)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a cancellation decides on what the worker committed before it`(cancelFirst: Boolean) {
        val job = workflow.startRun()
        val command = workflow.command(job)
        val cancelling = Callable<Any> { cancel(job) }
        val accepting = Callable<Any> { acceptance.accept(command) }
        val result = Executors.newFixedThreadPool(2).use { pool ->
            val futures = workflow.whileLocked(job.id) { holder ->
                (if (cancelFirst) listOf(cancelling, accepting) else listOf(accepting, cancelling))
                    .mapIndexed { index, action -> pool.submit(action).also { workflow.awaitBlocked(holder, index + 1) } }
            }
            futures.map { it.get(10, TimeUnit.SECONDS) }.filterIsInstance<AcceptResult>().single()
        }
        assertEquals("CANCELLED", workflow.status(job))
        if (cancelFirst) {
            assertEquals(AcceptResult.Ignored(IgnoreReason.JOB_NOT_READY), result)
            assertEquals(0, workflow.attempts(job))
        } else {
            assertRefused(job, (result as AcceptResult.Accepted).job)
            assertEquals(listOf("CANCELLED"), workflow.outcomes(job))
        }
    }

    /** 앞의 트랜잭션이 커밋하기 전에 뒤의 쪽을 시작한다. 스캔은 잠긴 행을 건너뛰고 나머지는 기다린다. */
    @ParameterizedTest
    @EnumSource(Rival::class)
    fun `a cancellation and a rival apply in the order they lock the job`(rival: Rival) = listOf(true, false).forEach { cancelFirst ->
        val contest = Contest(rival)
        val scan = rival == Rival.RECLAIM || rival == Rival.DUE_SCAN
        val (first, second) = if (cancelFirst) contest::cancelled to contest::moved else contest::moved to contest::cancelled
        Executors.newSingleThreadExecutor().use { pool ->
            val (applied, waiting) = checkNotNull(
                transactions.execute {
                    val applied = first()
                    val waiting = pool.submit(Callable { second() })
                    if (cancelFirst && scan) waiting.get(10, TimeUnit.SECONDS)
                    else workflow.awaitBlocked(DataSourceUtils.getConnection(dataSource), 1)
                    applied to waiting
                },
            )
            assertTrue(applied)
            val late = waiting.get(10, TimeUnit.SECONDS)
            contest.assertSettled(moved = if (cancelFirst) late else applied, cancelled = if (cancelFirst) applied else late)
            if (cancelFirst) assertFalse(contest.moved(), "취소한 작업은 다음에도 움직이지 않는다")
        }
    }

    /** 순서를 정하지 않는다. */
    @ParameterizedTest
    @EnumSource(Rival::class)
    fun `a cancellation and a rival at once leave one history`(rival: Rival) = repeat(20) {
        val contest = Contest(rival)
        val (cancelled, moved) = concurrently(2) { index -> if (index == 0) contest.cancelled() else contest.moved() }
        contest.assertSettled(moved, cancelled)
    }

    @Test
    fun `cancelling stops the running handler and frees its slot`() {
        val job = workflow.startRun()
        val running = accept(job)
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val handler = RecordingHandler { _, lease ->
            started.countDown()
            try {
                Thread.sleep(30_000)
            } catch (_: InterruptedException) {
                if (lease.lost) interrupted.countDown()
            }
        }
        val slots = ExecutionSlots(1)
        JobRunner(
            completion::heartbeat, completion::succeed, { job, failure -> completion.fail(job, failure) != null },
            leaseTtl = Duration.ofSeconds(60), heartbeatInterval = Duration.ofMillis(100),
            shutdownGrace = Duration.ofSeconds(10), heartbeatThreads = 1,
        ).use { runner ->
            runner.start(running, handler, checkNotNull(slots.tryReserve()))
            assertTrue(started.await(10, TimeUnit.SECONDS))
            cancel(job)
            assertTrue(interrupted.await(10, TimeUnit.SECONDS))
            eventually { slots.tryReserve() != null }
        }
        assertEndedOnce(job, running, cancelled = true)
    }

    /** P1-11. 시도를 다 쓴 작업도 사람이 다시 열면 한 번은 더 실행한다. */
    @Test
    fun `a failed job runs once more with a new command`() {
        val job = workflow.startRun()
        (1..3).forEach { generation ->
            assertNotNull(completion.fail(accept(job, generation), RetryableJobException("SOURCE_UNAVAILABLE")))
            workflow.makeDue(job)
            recovery.releaseDueRetries()
        }
        assertEquals("FAILED", workflow.status(job))

        val retried = retry(job)
        assertEquals(listOf("READY", 4), listOf(retried.status.name, retried.dispatchGeneration))
        assertEquals((1..4).toList(), workflow.commands(job).map { it.generation })
        assertEquals(listOf(mapOf("from" to "FAILED", "generation" to "4")), audits(job, "JOB_RETRIED"))
        assertEquals("SOURCE_UNAVAILABLE", workflow.jobRow(job)["last_error_code"].asString(), "앞의 실패는 끝날 때까지 보인다")

        // 앞의 명령이 다시 와도 새 시도를 시작하지 않는다
        assertEquals(AcceptResult.Duplicate, acceptance.accept(workflow.command(job, 3)))
        assertEquals("READY", workflow.status(job))
        assertTrue(completion.succeed(accept(job, generation = 4)))
        assertEquals("SUCCEEDED", workflow.status(job))
        assertEquals(4, workflow.attempts(job))
        assertTrue(workflow.jobRow(job)["last_error_code"].isNull)
    }

    /** 남은 시도가 있으면 늘리지 않는다. */
    @Test
    fun `a retry keeps the attempts that are left`() {
        val job = workflow.startRun()
        assertNotNull(completion.fail(accept(job), PermanentJobException("INPUT_REJECTED")))
        retry(job)
        assertEquals(listOf(1, 3), listOf("attempt", "max_attempts").map { workflow.jobRow(job)[it].asInt() })
        assertNotNull(completion.fail(accept(job, generation = 2), PermanentJobException("INPUT_REJECTED")))
        assertEquals(2, workflow.outbox(job).count { it == "JOB_FAILED" }, "실패할 때마다 알린다")
    }

    /** P1-11. 사라진 명령을 다시 낸 뒤에 앞의 명령이 뒤늦게 온다. */
    @Test
    fun `a lost command is replaced only for the generation that was checked`() {
        val job = workflow.startRun()
        val before = state(job)
        listOf(0, 2).forEach { assertThrows(JobStateConflictException::class.java) { reconcile(job, Resolution.REDISPATCH, READY, it) } }
        assertThrows(JobStateConflictException::class.java) { reconcile(job, Resolution.ABANDON, READY, 1) }
        assertThrows(JobStateConflictException::class.java) { retry(job) }
        assertEquals(before, state(job))

        assertEquals(2, reconcile(job, Resolution.REDISPATCH, READY, 1).dispatchGeneration)
        val after = state(job)
        assertThrows(JobStateConflictException::class.java) { reconcile(job, Resolution.REDISPATCH, READY, 1) }
        assertEquals(AcceptResult.Ignored(IgnoreReason.STALE_GENERATION), acceptance.accept(workflow.command(job)))
        assertEquals(after, state(job))
        assertEquals(
            listOf(mapOf("resolution" to "REDISPATCH", "from" to "READY", "generation" to "2")), audits(job, "JOB_RECONCILED"),
        )
        accept(job, generation = 2)
    }

    /**
     * READY 를 보고 결정하는 사이에 밀린 명령이 실행되면 generation 은 그대로인 채 상태만 바뀐다.
     * 그 결정으로 다시 내면 아무도 공급사를 확인하지 않은 채 요청이 두 번 나간다.
     */
    @ParameterizedTest
    @EnumSource(JobStatus::class, names = ["NEEDS_RECONCILIATION", "FAILED"])
    fun `a decision about a waiting command does not apply once the command has run`(end: JobStatus) {
        val job = workflow.startRun()
        val running = accept(job)
        val failure = if (end == FAILED) PermanentJobException("REQUEST_FAILED") else IllegalStateException("응답을 잃음")
        transactions.execute { externalCompletion.fail(running, failure) }
        val before = state(job)
        assertEquals(listOf("$end", 1), listOf(workflow.status(job), workflow.jobRow(job)["dispatch_generation"].asInt()))
        assertThrows(JobStateConflictException::class.java) { external { reconcile(job, Resolution.REDISPATCH, READY, 1, it) } }
        assertEquals(before, state(job))
        assertEquals(2, external { reconcile(job, Resolution.REDISPATCH, end, 1, it) }.dispatchGeneration)
    }

    /** 같은 사람이 두 번 누르면 키가 다르다. */
    @ParameterizedTest
    @ValueSource(strings = ["retry", "reconcile"])
    fun `the same decision at once is applied once`(action: String) {
        val job = workflow.startRun()
        if (action == "retry") assertNotNull(completion.fail(accept(job), PermanentJobException("INPUT_REJECTED")))
        val results = concurrently(4) {
            runCatching { if (action == "retry") retry(job) else reconcile(job, Resolution.REDISPATCH, READY, 1) }
        }
        assertEquals(1, results.count { it.isSuccess })
        results.mapNotNull { it.exceptionOrNull() }.forEach { assertInstanceOf(JobStateConflictException::class.java, it) }
        assertEquals("READY", workflow.status(job))
        assertEquals(listOf(1, 2), workflow.commands(job).map { it.generation })
        assertEquals(1, audits(job, if (action == "retry") "JOB_RETRIED" else "JOB_RECONCILED").size)
    }

    /** 취소하는 사이에 외부 요청이 접수됐을 수 있다. */
    @Test
    fun `cancelling a running external request waits for a person`() {
        val job = workflow.startRun()
        val running = accept(job)
        assertEquals("NEEDS_RECONCILIATION", external { cancel(job, it) }.status.name)
        assertEquals("CANCEL_REQUESTED", workflow.jobRow(job)["last_error_code"].asString())
        assertEquals(listOf("CANCELLED"), workflow.outcomes(job))
        assertEquals(
            listOf(mapOf("from" to "RUNNING", "to" to "NEEDS_RECONCILIATION", "generation" to "1")), audits(job, "JOB_CANCELLED"),
        )
        assertRefused(job, running)

        // 저절로 다시 실행되지 않고, 두 번 취소할 수도 없다
        val before = state(job)
        listOf(recovery.releaseDueRetries(), recovery.reclaimExpired(), recovery.releaseWaiting())
            .forEach { assertEquals(emptyList<Job>(), it) }
        assertThrows(JobStateConflictException::class.java) { cancel(job) }
        assertEquals(before, state(job))

        // 끝내는 결정은 앞의 lease 를 기다리지 않는다
        assertEquals("CANCELLED", reconcile(job, Resolution.ABANDON, NEEDS_RECONCILIATION, 1).status.name)
        assertEquals("CANCEL_REQUESTED", workflow.jobRow(job)["last_error_code"].asString())
        assertEquals(1, workflow.commands(job).size)
        val details = mapOf(
            "resolution" to "ABANDON", "from" to "NEEDS_RECONCILIATION", "generation" to "1", "lastErrorCode" to "CANCEL_REQUESTED",
        )
        assertEquals(listOf(details), audits(job, "JOB_RECONCILED"))
    }

    /** 앞의 실행은 취소된 줄 모르고 요청을 보낼 수 있다. */
    @Test
    fun `a cancelled external request is not sent again before its lease ends`() {
        val job = workflow.startRun()
        accept(job)
        external { cancel(job, it) }
        val before = state(job)
        assertThrows(JobStateConflictException::class.java) {
            external { reconcile(job, Resolution.REDISPATCH, NEEDS_RECONCILIATION, 1, it) }
        }
        assertEquals(before, state(job))
        assertEquals(1, workflow.change(job, "next_run_at = clock_timestamp()", "next_run_at > clock_timestamp()"))
        assertEquals(2, external { reconcile(job, Resolution.REDISPATCH, NEEDS_RECONCILIATION, 1, it) }.dispatchGeneration)
    }

    /** heartbeat 가 막혀 취소를 듣지 못하는 worker 도 자기 시계로 lease 를 먼저 잃는다. 새 명령은 그 뒤에만 나간다. */
    @Test
    fun `a cancelled run that never hears of it has stopped when the new command goes out`() {
        val ttl = Duration.ofSeconds(2)
        val completion = JobCompletion(jobs, outbox, ttl) { true }
        val job = workflow.startRun()
        val running = checkNotNull(
            transactions.execute { JobAcceptance(jobs, inbox, approvals, pauses, "test-worker", ttl).accept(workflow.command(job)) },
        ) as AcceptResult.Accepted
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val handler = RecordingHandler { _, lease ->
            started.countDown()
            try {
                Thread.sleep(30_000)
            } catch (_: InterruptedException) {
                if (lease.lost) stopped.countDown()
            }
        }
        val beats = AtomicInteger()
        JobRunner(
            heartbeat = { owner ->
                check(beats.getAndIncrement() == 0) { "DB 에 닿지 못함" }
                transactions.execute { completion.heartbeat(owner) } == true
            },
            completion::succeed, { job, failure -> completion.fail(job, failure) != null },
            leaseTtl = ttl, heartbeatInterval = Duration.ofMillis(200),
            shutdownGrace = Duration.ofSeconds(10), heartbeatThreads = 1,
        ).use { runner ->
            runner.start(running.job, handler, checkNotNull(ExecutionSlots(1).tryReserve()))
            assertTrue(started.await(10, TimeUnit.SECONDS))
            val leaseUntil = checkNotNull(workflow.leaseUntil(job))
            external { cancel(job, it) }
            eventually {
                runCatching { external { reconcile(job, Resolution.REDISPATCH, NEEDS_RECONCILIATION, 1, it) } }.isSuccess
            }
            assertTrue(stopped.await(1, TimeUnit.SECONDS), "새 명령이 나갔는데 앞의 실행이 멈추지 않았다")
            val sent = Contracts.json.readTree(workflow.envelope(workflow.eventId(job, 2)))["occurredAt"].asString()
            assertTrue(OffsetDateTime.parse(sent).toInstant() >= leaseUntil, "$sent $leaseUntil")
        }
    }

    /** 어긋난 작업도 멈출 수 있어야 한다. */
    @Test
    fun `cancelling a job whose attempt is already closed is reported`(output: CapturedOutput) {
        val job = workflow.startRun()
        accept(job)
        workflow.jdbc.sql("UPDATE job_attempts SET ended_at = clock_timestamp(), outcome = 'SUCCEEDED' WHERE job_id = ?")
            .param(job.id).update()
        assertEquals("CANCELLED", cancel(job).status.name)
        assertEquals(listOf("SUCCEEDED"), workflow.outcomes(job))
        val errors = output.all.lines().filter { " ERROR " in it }
        assertTrue("jobId=${job.id}" in errors.single(), errors.toString())
    }

    /** 아직 요청을 보내지 않았다. */
    @ParameterizedTest
    @ValueSource(strings = ["READY", "RETRY_WAIT"])
    fun `cancelling an external request that is not running ends it`(status: String) {
        val job = workflow.startRun()
        workflow.change(job, "status = '$status'")
        assertEquals("CANCELLED", external { cancel(job, it) }.status.name)
        assertTrue(workflow.jobRow(job)["last_error_code"].isNull)
    }

    /** 접수된 뒤 실패가 확정된 요청일 수 있다. 다시 보내면 비용이 또 들어 재시도가 아니라 대조로만 연다. */
    @Test
    fun `a failed external request is reopened only by a decision about it`() {
        val job = workflow.startRun()
        workflow.change(job, "max_attempts = 1")
        assertNotNull(completion.fail(accept(job), PermanentJobException("REQUEST_FAILED")))
        val before = state(job)
        listOf<(JobService) -> Job>(
            { retry(job, it) },
            { reconcile(job, Resolution.ABANDON, FAILED, 1, it) },
            { reconcile(job, Resolution.REDISPATCH, FAILED, 2, it) },
        ).forEach { refused -> assertThrows(JobStateConflictException::class.java) { external(refused) } }
        // 외부 효과가 없는 작업은 거꾸로 재시도만 받는다
        assertThrows(JobStateConflictException::class.java) { reconcile(job, Resolution.REDISPATCH, FAILED, 1) }
        assertEquals(before, state(job))

        val reopened = external { reconcile(job, Resolution.REDISPATCH, FAILED, 1, it) }
        assertEquals(listOf("READY", 2), listOf(reopened.status.name, reopened.dispatchGeneration))
        val details = mapOf("resolution" to "REDISPATCH", "from" to "FAILED", "generation" to "2", "lastErrorCode" to "REQUEST_FAILED")
        assertEquals(listOf(details), audits(job, "JOB_RECONCILED"))
        assertEquals(2, accept(job, generation = 2).attempt)
    }

    /** [rival] 이 움직일 수 있는 작업 하나. */
    private inner class Contest(private val rival: Rival) {
        private val job = workflow.startRun()
        private val running = accept(job)
        private val before: String

        init {
            if (rival == Rival.RECLAIM) workflow.expireLease(job)
            if (rival == Rival.DUE_SCAN) {
                checkNotNull(completion.fail(running, RetryableJobException("SOURCE_UNAVAILABLE")))
                workflow.makeDue(job)
            }
            before = workflow.status(job)
        }

        fun cancelled(): Boolean = runCatching { cancel(job) }
            .onFailure { assertInstanceOf(JobStateConflictException::class.java, it) }.isSuccess

        fun moved(): Boolean = when (rival) {
            Rival.RECLAIM -> recovery.reclaimExpired().isNotEmpty()
            Rival.DUE_SCAN -> recovery.releaseDueRetries().isNotEmpty()
            Rival.RETRYABLE_FAILURE -> completion.fail(running, RetryableJobException("SOURCE_UNAVAILABLE")) != null
            Rival.PERMANENT_FAILURE -> completion.fail(running, PermanentJobException("INPUT_REJECTED")) != null
        }

        /** 상태와 시도, 명령, 이벤트, 감사가 모두 같은 순서를 가리킨다. */
        fun assertSettled(moved: Boolean, cancelled: Boolean) {
            val from = if (moved) "${rival.after}" else before
            val generation = if (moved) rival.generation else 1
            assertEquals(from != "FAILED", cancelled)
            val row = workflow.jobRow(job)
            assertEquals(if (cancelled) "CANCELLED" else "FAILED", row["status"].asString())
            assertEquals(generation, row["dispatch_generation"].asInt())
            assertTrue(listOf("lease_token", "lease_until", "worker_id").all { row[it].isNull })
            assertEquals(listOf(if (moved || rival == Rival.DUE_SCAN) rival.outcome else "CANCELLED"), workflow.outcomes(job))
            assertEquals((1..generation).toList(), workflow.commands(job).map { it.generation })
            val events = List(generation) { "DISCOVERY_RUN_REQUESTED" } + listOf("JOB_FAILED").filterNot { cancelled }
            assertEquals(events, workflow.outbox(job))
            val audit = mapOf("from" to from, "to" to "CANCELLED", "generation" to "$generation")
            assertEquals(listOf(audit).filter { cancelled }, audits(job, "JOB_CANCELLED"))
            assertRefused(job, running)
        }
    }

    private fun external(action: (JobService) -> Job): Job = checkNotNull(transactions.execute { action(external) })

    private fun retry(job: Job, service: JobService = this.service): Job =
        applied { service.retry(workflow.actor, job.id, request("retryJob"), "trace", it) }

    private fun cancel(job: Job, service: JobService = this.service): Job =
        applied { service.cancel(workflow.actor, job.id, request("cancelJob"), "trace", it) }

    private fun reconcile(
        job: Job, resolution: Resolution, status: JobStatus, generation: Int, service: JobService = this.service,
    ): Job = applied {
        service.reconcile(workflow.actor, job.id, resolution, status, generation, request("reconcileJob"), "trace", it)
    }

    /** 응답을 만들 때 받은 작업. */
    private fun applied(action: ((Job) -> StoredResponse) -> StoredResponse): Job {
        lateinit var applied: Job
        action { job -> StoredResponse(202, "{}").also { applied = job } }
        return applied
    }

    private fun request(operation: String) = IdempotentRequest(operation, randomKey(), stableHash("test"))

    private fun accept(job: Job, generation: Int = 1): AcceptedJob =
        (acceptance.accept(workflow.command(job, generation)) as AcceptResult.Accepted).job

    /** 최종 상태와 시도, 이벤트, 감사, 멱등 기록이 모두 같은 쪽을 가리킨다. */
    private fun assertEndedOnce(job: Job, owner: AcceptedJob, cancelled: Boolean) {
        val end = if (cancelled) "CANCELLED" else "SUCCEEDED"
        val row = workflow.jobRow(job)
        assertEquals(end, row["status"].asString())
        assertTrue(listOf("lease_token", "lease_until", "worker_id").all { row[it].isNull })
        assertEquals(listOf(end), workflow.outcomes(job))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED") + listOf("JOB_SUCCEEDED").filterNot { cancelled }, workflow.outbox(job))
        val audit = mapOf("from" to "RUNNING", "to" to "CANCELLED", "generation" to "1")
        assertEquals(listOf(audit).filter { cancelled }, audits(job, "JOB_CANCELLED"))
        assertRefused(job, owner)
        assertThrows(JobStateConflictException::class.java) { cancel(job) }
        // 거절된 요청은 키를 쓰지 않는다
        assertEquals(
            workflow.jdbc.count("audit_log WHERE action = 'JOB_CANCELLED' AND channel_id = ?", job.channelId),
            workflow.jdbc.count("idempotent_requests WHERE operation = 'cancelJob' AND channel_id = ?", job.channelId),
        )
    }

    private fun assertRefused(job: Job, owner: AcceptedJob) {
        val before = state(job)
        assertFalse(completion.heartbeat(owner))
        assertFalse(completion.succeed(owner))
        assertNull(completion.fail(owner, PermanentJobException("STALE_OWNER")))
        assertEquals(before, state(job))
    }

    private fun state(job: Job) =
        listOf(workflow.jobRow(job), workflow.outcomes(job), workflow.outbox(job), workflow.jdbc.count("audit_log WHERE entity_id = ?", job.id))

    private fun audits(job: Job, action: String): List<Map<String, String>> =
        workflow.jdbc.sql("SELECT safe_details::text FROM audit_log WHERE entity_id = ? AND action = ? AND actor_id = ?")
            .params(job.id, action, workflow.actor.userId).query(String::class.java).list()
            .map { details -> Contracts.json.readTree(details).properties().associate { it.key to it.value.asString() } }
}
