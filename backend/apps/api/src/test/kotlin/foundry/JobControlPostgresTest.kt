package foundry

import foundry.application.audit.AuditStore
import foundry.application.channel.ChannelAccess
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.IdempotentRequests
import foundry.application.idempotency.StoredResponse
import foundry.application.job.AcceptResult
import foundry.application.job.AcceptedJob
import foundry.application.job.ExecutionSlots
import foundry.application.job.IgnoreReason
import foundry.application.job.Job
import foundry.application.job.JobAcceptance
import foundry.application.job.JobCompletion
import foundry.application.job.JobRecovery
import foundry.application.job.JobRunner
import foundry.application.job.JobService
import foundry.application.job.JobStateConflictException
import foundry.application.job.JobStore
import foundry.application.job.OutboxStore
import foundry.application.job.PermanentJobException
import foundry.application.job.Resolution
import foundry.application.job.RetryableJobException
import foundry.application.stableHash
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 사람이 하는 재시도, 취소, 대조와 worker 의 경합. P1-11 의 이전 generation 재처리와 감사, P1-13 */
@WorkflowTest
class JobControlPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val service: JobService,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val recovery: JobRecovery,
    private val transactions: TransactionTemplate,
    access: ChannelAccess,
    requests: IdempotentRequests,
    jobs: JobStore,
    outbox: OutboxStore,
    audit: AuditStore,
) {
    /** 작업의 종류를 외부 효과가 있는 것으로 다룬다. Spring 빈이 아니라 트랜잭션은 부르는 쪽이 연다. */
    private val external = JobService(access, requests, jobs, outbox, audit) { true }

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
            completion::heartbeat, completion::succeed, completion::fail,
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
            assertTrue(completion.fail(accept(job, generation), RetryableJobException("SOURCE_UNAVAILABLE")))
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
        assertTrue(completion.fail(accept(job), PermanentJobException("INPUT_REJECTED")))
        retry(job)
        assertEquals(listOf(1, 3), listOf("attempt", "max_attempts").map { workflow.jobRow(job)[it].asInt() })
        assertTrue(completion.fail(accept(job, generation = 2), PermanentJobException("INPUT_REJECTED")))
        assertEquals(2, workflow.outbox(job).count { it == "JOB_FAILED" }, "실패할 때마다 알린다")
    }

    /** P1-11. 사라진 명령을 다시 낸 뒤에 앞의 명령이 뒤늦게 온다. */
    @Test
    fun `a lost command is replaced only for the generation that was checked`() {
        val job = workflow.startRun()
        val before = state(job)
        listOf(0, 2).forEach { assertThrows(JobStateConflictException::class.java) { reconcile(job, Resolution.REDISPATCH, it) } }
        assertThrows(JobStateConflictException::class.java) { reconcile(job, Resolution.ABANDON, 1) }
        assertThrows(JobStateConflictException::class.java) { retry(job) }
        assertEquals(before, state(job))

        assertEquals(2, reconcile(job, Resolution.REDISPATCH, 1).dispatchGeneration)
        val after = state(job)
        assertThrows(JobStateConflictException::class.java) { reconcile(job, Resolution.REDISPATCH, 1) }
        assertEquals(AcceptResult.Ignored(IgnoreReason.STALE_GENERATION), acceptance.accept(workflow.command(job)))
        assertEquals(after, state(job))
        assertEquals(
            listOf(mapOf("resolution" to "REDISPATCH", "from" to "READY", "generation" to "2")), audits(job, "JOB_RECONCILED"),
        )
        accept(job, generation = 2)
    }

    /** 같은 사람이 두 번 누르면 키가 다르다. */
    @ParameterizedTest
    @ValueSource(strings = ["retry", "reconcile"])
    fun `the same decision at once is applied once`(action: String) {
        val job = workflow.startRun()
        if (action == "retry") assertTrue(completion.fail(accept(job), PermanentJobException("INPUT_REJECTED")))
        val results = concurrently(4) {
            runCatching { if (action == "retry") retry(job) else reconcile(job, Resolution.REDISPATCH, 1) }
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
        assertEquals(listOf(mapOf("from" to "RUNNING", "to" to "NEEDS_RECONCILIATION")), audits(job, "JOB_CANCELLED"))
        assertRefused(job, running)

        // 저절로 다시 실행되지 않고, 두 번 취소할 수도 없다
        val before = state(job)
        listOf(recovery.releaseDueRetries(), recovery.reclaimExpired(), recovery.releaseWaiting())
            .forEach { assertEquals(emptyList<Job>(), it) }
        assertThrows(JobStateConflictException::class.java) { cancel(job) }
        assertEquals(before, state(job))

        assertEquals("CANCELLED", reconcile(job, Resolution.ABANDON, 1).status.name)
        assertEquals("CANCEL_REQUESTED", workflow.jobRow(job)["last_error_code"].asString())
        assertEquals(1, workflow.commands(job).size)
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
        assertTrue(completion.fail(accept(job), PermanentJobException("REQUEST_FAILED")))
        val before = state(job)
        listOf<(JobService) -> Job>(
            { retry(job, it) },
            { reconcile(job, Resolution.ABANDON, 1, it) },
            { reconcile(job, Resolution.REDISPATCH, 2, it) },
        ).forEach { refused -> assertThrows(JobStateConflictException::class.java) { external(refused) } }
        // 외부 효과가 없는 작업은 거꾸로 재시도만 받는다
        assertThrows(JobStateConflictException::class.java) { reconcile(job, Resolution.REDISPATCH, 1) }
        assertEquals(before, state(job))

        val reopened = external { reconcile(job, Resolution.REDISPATCH, 1, it) }
        assertEquals(listOf("READY", 2), listOf(reopened.status.name, reopened.dispatchGeneration))
        assertEquals(
            listOf(mapOf("resolution" to "REDISPATCH", "from" to "FAILED", "generation" to "2")), audits(job, "JOB_RECONCILED"),
        )
        assertEquals(2, accept(job, generation = 2).attempt)
    }

    private fun external(action: (JobService) -> Job): Job = checkNotNull(transactions.execute { action(external) })

    private fun retry(job: Job, service: JobService = this.service): Job =
        applied { service.retry(workflow.actor, job.id, request("retryJob"), "trace", it) }

    private fun cancel(job: Job, service: JobService = this.service): Job =
        applied { service.cancel(workflow.actor, job.id, request("cancelJob"), "trace", it) }

    private fun reconcile(job: Job, resolution: Resolution, generation: Int, service: JobService = this.service): Job =
        applied { service.reconcile(workflow.actor, job.id, resolution, generation, request("reconcileJob"), "trace", it) }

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
        assertEquals(if (cancelled) listOf(mapOf("from" to "RUNNING", "to" to "CANCELLED")) else emptyList(), audits(job, "JOB_CANCELLED"))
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
        assertFalse(completion.fail(owner, PermanentJobException("STALE_OWNER")))
        assertEquals(before, state(job))
    }

    private fun state(job: Job) =
        listOf(workflow.jobRow(job), workflow.outcomes(job), workflow.outbox(job), workflow.jdbc.count("audit_log WHERE entity_id = ?", job.id))

    private fun audits(job: Job, action: String): List<Map<String, String>> =
        workflow.jdbc.sql("SELECT safe_details::text FROM audit_log WHERE entity_id = ? AND action = ? AND actor_id = ?")
            .params(job.id, action, workflow.actor.userId).query(String::class.java).list()
            .map { details -> Contracts.json.readTree(details).properties().associate { it.key to it.value.asString() } }
}
