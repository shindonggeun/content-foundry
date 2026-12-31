package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.ReviewedScript
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addChannel
import foundry.support.concurrently
import foundry.support.count
import foundry.support.randomKey
import foundry.support.whileFailing
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.dao.DataAccessException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P3-50. 정지한 채널의 명령은 보류하고 확정한다. 재개하면 한 번만 실행한다. */
@WorkflowTest
class HeldCommandPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val recovery: JobRecovery,
    private val service: JobService,
    private val jobs: JobStore,
    private val pauses: ProductionPauseStore,
    private val transactions: TransactionTemplate,
    private val beans: ApplicationContext,
) {
    private val local get() = ProductionPause.Channel(workflow.channel)

    @BeforeEach
    fun reset() = workflow.reset()

    @AfterEach
    fun resumeAll() = listOf(ProductionPause.Global, local).forEach { pauses.change(it, false) }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a held command uses no attempt and runs once after resume`(global: Boolean) {
        val scope = if (global) ProductionPause.Global else local
        val job = workflow.startRun()
        val command = workflow.command(job)
        pauses.change(scope, true)

        val held = listOf(AcceptResult.Duplicate, AcceptResult.Duplicate, AcceptResult.Held)
        assertEquals(held, handled(3) { acceptance.accept(command) })
        val row = workflow.jobRow(job)
        assertEquals(listOf("RETRY_WAIT", "PRODUCTION_PAUSED"), listOf("status", "last_error_code").map { row[it].asString() })
        assertEquals(listOf(0, 3, 1), listOf("attempt", "max_attempts", "dispatch_generation").map { row[it].asInt() })
        assertTrue(listOf("lease_token", "lease_until", "worker_id").all { row[it].isNull })
        // 정지를 보지 않는 이전 orchestrator 가 곧바로 다시 내지 않는다
        val (from, due) = listOf("updated_at", "next_run_at").map { OffsetDateTime.parse(row[it].asString()) }
        assertTrue(Duration.between(from, due) in Duration.ofSeconds(59)..Duration.ofSeconds(61), "$from $due")
        assertEquals(0, workflow.attempts(job))
        assertEquals(mapOf(command.eventId to "PRODUCTION_PAUSED"), workflow.inbox())

        workflow.makeDue(job)
        assertEquals(emptyList<UUID>(), released())
        assertEquals(listOf(command), workflow.commands(job))

        pauses.change(scope, false)
        assertEquals(listOf(job.id), concurrently(3) { released() }.flatten())
        assertEquals(AcceptResult.Duplicate, acceptance.accept(command))
        val accepted = handled(2) { acceptance.accept(workflow.command(job, 2)) }
        assertEquals(AcceptResult.Duplicate, accepted.first())
        val running = (accepted.last() as AcceptResult.Accepted).job
        assertEquals(listOf(1, 2), listOf(running.attempt, running.generation))
        assertTrue(completion.succeed(running))
        assertEquals(emptyList<UUID>(), released())
        assertEquals(listOf("SUCCEEDED"), workflow.outcomes(job))
        assertEquals(2, workflow.commands(job).size)
    }

    /** 정지가 먼저면 보류하고, 수락이 먼저면 실행한다. 재개를 기다린 수락은 보류하지 않는다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an acceptance that waited for a pause or a resume follows it`(pausing: Boolean) {
        val job = workflow.startRun()
        val command = workflow.command(job)
        pauses.change(local, !pausing)
        val waiting = transactions.execute {
            pauses.change(local, pausing)
            CompletableFuture.supplyAsync { acceptance.accept(command) }.also { awaitWaiter() }
        }!!.get(10, TimeUnit.SECONDS)
        assertEquals(if (pausing) "RETRY_WAIT" else "RUNNING", workflow.status(job))
        assertEquals(pausing, waiting == AcceptResult.Held)
    }

    @Test
    fun `a pause waits for the acceptance that came first`() {
        val job = workflow.startRun()
        val pause = transactions.execute {
            assertTrue(acceptance.accept(workflow.command(job)) is AcceptResult.Accepted)
            CompletableFuture.supplyAsync { pauses.change(local, true) }.also { awaitWaiter() }
        }!!
        pause.get(10, TimeUnit.SECONDS)
        assertEquals("RUNNING", workflow.status(job))
    }

    /** 스캔이 명령을 낸 직후에 정지했거나, 정지를 보지 않는 이전 orchestrator 가 냈다. */
    @Test
    fun `a command released just before a pause is held again without an attempt`() {
        val job = held()
        repeat(4) { round ->
            pauses.change(local, false)
            workflow.makeDue(job)
            assertEquals(listOf(job.id), released())
            pauses.change(local, true)
            assertEquals(AcceptResult.Held, acceptance.accept(workflow.command(job, round + 2)))
        }
        assertEquals(0, workflow.jobRow(job)["attempt"].asInt())
        pauses.change(local, false)
        workflow.makeDue(job)
        released()
        assertEquals(1, workflow.commands(job).map(acceptance::accept).count { it is AcceptResult.Accepted })
        assertEquals(1, workflow.attempts(job))
    }

    @Test
    fun `a hold that could not be saved leaves no inbox row and is judged again`() {
        val job = workflow.startRun()
        val command = workflow.command(job)
        pauses.change(local, true)
        workflow.jdbc.whileFailing("UPDATE", "jobs", "NEW.id = '${job.id}'") {
            assertThrows(DataAccessException::class.java) { acceptance.accept(command) }
        }
        assertEquals("READY" to emptyMap<UUID, String>(), workflow.status(job) to workflow.inbox())
        assertEquals(AcceptResult.Held, acceptance.accept(command))
    }

    /** 한 묶음(20)보다 많고 때도 먼저 된 작업이 정지한 채널에 쌓여 있다. */
    @Test
    fun `jobs of a paused channel do not push out the recovery of others`() {
        val other = workflow.jdbc.addChannel()
        val theirs = List(2) { insert(other) }
        val done = insert(other)
        val late = insertAfter(done)
        val before = insert(workflow.channel)
        val stuck = List(25) { insert(workflow.channel) } + List(25) { insertAfter(before) }
        stuck.take(25).forEach { workflow.change(it, "status = 'RETRY_WAIT', next_run_at = now() - INTERVAL '1 hour'") }
        theirs.forEach { workflow.change(it, "status = 'RETRY_WAIT', next_run_at = now()") }
        workflow.jdbc.sql("UPDATE jobs SET status = 'SUCCEEDED', updated_at = now() - INTERVAL '1 hour' WHERE status = 'READY'").update()
        pauses.change(local, true)

        assertEquals(theirs.map { it.id }.toSet(), released().toSet())
        assertEquals(listOf(late.id), recovery.releaseWaiting().map { it.id })

        workflow.change(theirs[0], "status = 'RETRY_WAIT', next_run_at = now()")
        workflow.change(done, "status = 'READY'")
        val later = insertAfter(done)
        workflow.finishedAgo(done.also { workflow.change(it, "status = 'SUCCEEDED'") }, 60)
        pauses.change(ProductionPause.Global, true)
        assertEquals(emptyList<UUID>(), released() + recovery.releaseWaiting().map { it.id })

        listOf(ProductionPause.Global, local).forEach { pauses.change(it, false) }
        val opened = List(4) { released() + recovery.releaseWaiting().map { it.id } }.flatten()
        assertEquals((stuck + theirs[0] + later).map { it.id }.toSet(), opened.toSet())
        assertEquals(opened.toSet().size, opened.size)
    }

    @Test
    fun `a held job can be cancelled and never comes back`() {
        val job = held()
        val request = IdempotentRequest("cancelJob", randomKey(), stableHash("test"))
        service.cancel(workflow.actor, job.id, request, "trace") { StoredResponse(200, "{}") }
        workflow.change(job, "next_run_at = now()")
        pauses.change(local, false)
        assertEquals(emptyList<UUID>(), released())
        assertEquals(AcceptResult.Duplicate, acceptance.accept(workflow.command(job)))
        assertEquals("CANCELLED" to 0, workflow.status(job) to workflow.attempts(job))
    }

    /** 승인은 보류하기 전에도, 재개한 뒤의 명령에서도 본다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a job whose approval ended is blocked instead of run`(beforeHold: Boolean) {
        val script = ReviewedScript(beans, workflow.actor, workflow.channel)
        val revision = script.edit()
        val job = script.start(revision, script.decide(revision))
        if (beforeHold) script.edit()
        pauses.change(local, true)
        val stale = AcceptResult.Ignored(IgnoreReason.APPROVAL_STALE)
        assertEquals(if (beforeHold) stale else AcceptResult.Held, acceptance.accept(workflow.command(job)))
        if (!beforeHold) {
            script.edit()
            pauses.change(local, false)
            workflow.makeDue(job)
            assertEquals(listOf(job.id), released())
            assertEquals(stale, acceptance.accept(workflow.command(job, 2)))
        }
        assertEquals("BLOCKED" to 0, workflow.status(job) to workflow.attempts(job))
    }

    /** 실행하던 외부 요청의 결과를 모르면 정지 중에도 사람에게 맡기고, 재개해도 다시 보내지 않는다. */
    @Test
    fun `an unresolved job is neither held nor sent again`() {
        val job = workflow.startRun()
        val command = workflow.command(job)
        acceptance.accept(command)
        workflow.change(job, "type = '${JobType.NARRATION_LINE}'")
        pauses.change(local, true)
        workflow.expireLease(job)
        assertEquals(listOf(job.id), recovery.reclaimExpired().map { it.id })
        val before = workflow.jobRow(job)
        assertEquals("NEEDS_RECONCILIATION", before["status"].asString())
        val again = command.copy(eventId = UUID.randomUUID(), type = JobType.NARRATION_LINE)
        assertEquals(AcceptResult.Ignored(IgnoreReason.JOB_NOT_READY), acceptance.accept(again))
        pauses.change(local, false)
        assertEquals(emptyList<UUID>(), released() + recovery.reclaimExpired().map { it.id })
        assertEquals(before, workflow.jobRow(job))
        assertEquals(1, workflow.outbox(job).size)
    }

    private fun held(): Job = workflow.startRun().also {
        pauses.change(local, true)
        assertEquals(AcceptResult.Held, acceptance.accept(workflow.command(it)))
    }

    private fun released() = recovery.releaseDueRetries().map { it.id }

    /** [times] 번 함께 처리한 결과. 먼저 처리한 하나가 마지막에 온다. */
    private fun handled(times: Int, accept: () -> AcceptResult) =
        concurrently(times) { accept() }.sortedBy { it != AcceptResult.Duplicate }

    private fun newJob(channel: UUID) = UUID.randomUUID().let {
        NewJob(it, channel, JobType.DISCOVERY_RUN, mapOf("requestId" to "$it"), "trace-$it")
    }

    private fun insert(channel: UUID) = transactions.execute { jobs.insertReady(newJob(channel)) }!!

    /** 결과 이벤트를 받지 못해 [before] 가 끝난 뒤에도 기다리는 작업. */
    private fun insertAfter(before: Job) =
        transactions.execute { jobs.insertAfter(newJob(before.channelId), setOf(before.id)) }!!

    private fun awaitWaiter() = await().pollInSameThread().atMost(Duration.ofSeconds(8)).until {
        workflow.jdbc.count(
            "pg_locks WHERE locktype = 'advisory' AND NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))",
        ) > 0
    }
}
