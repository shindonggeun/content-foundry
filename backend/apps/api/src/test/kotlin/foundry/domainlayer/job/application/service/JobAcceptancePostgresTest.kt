package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addChannel
import foundry.support.concurrently
import foundry.support.count
import foundry.support.randomKey
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 수락 트랜잭션이 남기는 행. */
@WorkflowTest
class JobAcceptancePostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val service: JobService,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val pauses: ProductionPauseStore,
    private val transactions: TransactionTemplate,
) {
    @BeforeEach
    fun reset() = workflow.reset()

    private fun start(channel: UUID, key: String) = service.startDiscoveryRun(
        workflow.actor, channel, IdempotentRequest("startDiscoveryRun", key, stableHash("test")), "pause-test",
    ) { StoredResponse(202, it.id.toString()) }

    private fun assertCreated(channel: UUID, count: Int) {
        val jdbc = workflow.jdbc
        assertEquals(count, jdbc.count("jobs WHERE channel_id = ?", channel))
        assertEquals(count, jdbc.count("outbox_events WHERE channel_id = ?", channel))
        assertEquals(count, jdbc.count("audit_log WHERE action = 'JOB_REQUESTED' AND channel_id = ?", channel))
        assertEquals(count, jdbc.count("idempotent_requests WHERE operation = 'startDiscoveryRun' AND channel_id = ?", channel))
    }

    /** 잠금을 먼저 잡은 트랜잭션이 실제로 상대를 막는 것을 확인하고 나서 커밋한다. */
    private fun awaitWaiter() {
        await().pollInSameThread().atMost(Duration.ofSeconds(8)).until {
            workflow.jdbc.count(
                "pg_locks WHERE locktype = 'advisory' AND NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))",
            ) > 0
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `pause wins before creation and the same request can be accepted once after resume`(global: Boolean) {
        val channel = workflow.channel
        val scope = if (global) ProductionPause.Global else ProductionPause.Channel(channel)
        val key = randomKey()
        val other = workflow.jdbc.addChannel()
        workflow.jdbc.sql("INSERT INTO channel_members (channel_id, user_id, role) VALUES (?, ?, 'OWNER')")
            .params(other, workflow.actor.userId).update()
        try {
            val waiting = transactions.execute {
                pauses.change(scope, true)
                val result = CompletableFuture.supplyAsync { runCatching { start(channel, key) } }
                awaitWaiter()
                result
            }!!
            val failure = waiting.get(10, TimeUnit.SECONDS).exceptionOrNull()
            assertTrue(failure is JobStateConflictException, failure.toString())
            assertCreated(channel, 0)
            if (global) {
                assertThrows(JobStateConflictException::class.java) { start(other, key) }
                assertCreated(other, 0)
            } else {
                start(other, key)
                assertCreated(other, 1)
            }
        } finally {
            pauses.change(scope, false)
        }
        val replies = concurrently(4) { start(channel, key) }
        assertEquals(1, replies.distinct().size)
        assertEquals(1, workflow.jdbc.count("outbox_events WHERE job_id = ?", UUID.fromString(replies.first().body)))
        assertCreated(channel, 1)
    }

    /** 요청 키와 별개인 업무 키. 예약 수집처럼 서로 다른 작업 ID로 같은 날짜를 접수한다. */
    @Test
    fun `concurrent inserts with the same business key after resume produce one job and command`() {
        val channel = workflow.channel
        val scope = ProductionPause.Channel(channel)
        val input = mapOf("scheduledDate" to "2026-12-31")
        fun enqueue() = transactions.execute {
            val job = NewJob(UUID.randomUUID(), channel, JobType.DISCOVERY_RUN, input, "scheduled")
            jobs.insertReady(job).also { outbox.appendCommand(it) }
        }!!

        pauses.change(scope, true)
        try {
            assertThrows(JobStateConflictException::class.java) { enqueue() }
            assertCreated(channel, 0)
        } finally {
            pauses.change(scope, false)
        }
        val attempts = concurrently(2) { runCatching { enqueue() } }
        val job = attempts.mapNotNull { it.getOrNull() }.single()
        val duplicate = attempts.mapNotNull { it.exceptionOrNull() }.single()
        assertTrue(duplicate is DuplicateKeyException && "jobs_business_key" in duplicate.message.orEmpty(), duplicate.toString())
        assertEquals(1, workflow.jdbc.count("jobs WHERE channel_id = ?", channel))
        assertEquals(1, workflow.jdbc.count("outbox_events WHERE channel_id = ?", channel))
        assertEquals(1, workflow.commands(job).size)
    }

    @Test
    fun `a committed request can be replayed during and after a later pause`() {
        val channel = workflow.channel
        val scope = ProductionPause.Channel(channel)
        val key = randomKey()
        val first = try {
            val (reply, waiting) = transactions.execute {
                val response = start(channel, key)
                val change = CompletableFuture.supplyAsync { pauses.change(scope, true) }
                awaitWaiter()
                response to change
            }!!
            waiting.get(10, TimeUnit.SECONDS)
            assertEquals(reply, start(channel, key))
            assertThrows(JobStateConflictException::class.java) { start(channel, randomKey()) }
            reply
        } finally {
            pauses.change(scope, false)
        }
        assertEquals(first, start(channel, key))
        assertCreated(channel, 1)
    }

    @Test
    fun `queued command rolls back its inbox while paused and starts once after resume`() {
        val job = workflow.startRun()
        val command = workflow.command(job)
        val scope = ProductionPause.Channel(job.channelId)
        val before = workflow.jobRow(job)
        pauses.change(scope, true)
        try {
            assertThrows(JobStateConflictException::class.java) { acceptance.accept(command) }
            assertEquals(before, workflow.jobRow(job))
            assertTrue(workflow.inbox().isEmpty())
            assertEquals(0, workflow.attempts(job))
        } finally {
            pauses.change(scope, false)
        }
        assertTrue(acceptance.accept(command) is AcceptResult.Accepted)
        assertEquals(AcceptResult.Duplicate, acceptance.accept(command))
        assertEquals(1, workflow.attempts(job))
        assertEquals(listOf(command), workflow.commands(job))
    }

    @Test
    fun `accepted command starts the first attempt with a lease`() {
        val job = workflow.startRun()
        val command = workflow.command(job)
        val accepted = (acceptance.accept(command) as AcceptResult.Accepted).job

        val row = workflow.jobRow(job)
        assertEquals(listOf("RUNNING", "${accepted.leaseToken}"), listOf("status", "lease_token").map { row[it].asString() })
        assertEquals(listOf(1, 1), listOf("attempt", "dispatch_generation").map { row[it].asInt() })
        val (start, end) = listOf("updated_at", "lease_until").map { OffsetDateTime.parse(row[it].asString()) }
        assertEquals(Duration.ofSeconds(60), Duration.between(start, end))
        assertEquals(
            1,
            workflow.jdbc.count(
                """
                job_attempts a JOIN jobs j ON j.id = a.job_id AND j.channel_id = a.channel_id
                WHERE a.job_id = ? AND a.attempt_no = 1 AND a.dispatch_generation = 1 AND a.ended_at IS NULL
                  AND a.worker_id = j.worker_id AND a.trace_id = j.trace_id
                """,
                job.id,
            ),
        )
        assertEquals(mapOf(command.eventId to "ACCEPTED"), workflow.inbox())
    }

    @ParameterizedTest
    @EnumSource(IgnoreReason::class, names = ["APPROVAL_STALE"], mode = EnumSource.Mode.EXCLUDE)
    fun `ignored command records why and changes nothing`(reason: IgnoreReason) {
        val job = workflow.startRun()
        val command = workflow.command(job)
        val ignored = when (reason) {
            IgnoreReason.JOB_NOT_FOUND -> command.copy(jobId = UUID.randomUUID())
            IgnoreReason.ENVELOPE_MISMATCH -> command.copy(channelId = UUID.randomUUID())
            IgnoreReason.STALE_GENERATION -> command.after("dispatch_generation = 2")
            IgnoreReason.GENERATION_AHEAD -> command.copy(generation = 2)
            IgnoreReason.JOB_NOT_READY -> command.after("status = 'CANCELLED'")
            IgnoreReason.APPROVAL_STALE -> error("작업도 바꾼다. JobApprovalPostgresTest 가 본다")
            IgnoreReason.ATTEMPTS_EXHAUSTED -> command.after("attempt = max_attempts")
        }
        val before = workflow.jobRow(job)
        assertEquals(AcceptResult.Ignored(reason), acceptance.accept(ignored))
        assertEquals(AcceptResult.Duplicate, acceptance.accept(ignored))
        assertEquals(before, workflow.jobRow(job))
        assertEquals(0, workflow.attempts(job))
        assertEquals(mapOf(command.eventId to reason.name), workflow.inbox())
    }

    /** 무시로 적으면 때가 돼도 실행되지 않으므로 롤백하고 다시 받는다. */
    @Test
    fun `command that comes before its time leaves nothing`() {
        val job = workflow.startRun()
        val command = workflow.command(job).after("next_run_at = CURRENT_TIMESTAMP + INTERVAL '1 hour'")
        assertThrows(IllegalStateException::class.java) { acceptance.accept(command) }
        assertEquals(0, workflow.inbox().size)
        command.after("next_run_at = CURRENT_TIMESTAMP")
        assertTrue(acceptance.accept(command) is AcceptResult.Accepted)
    }

    @Test
    fun `the same command handled at once is accepted once`() {
        val job = workflow.startRun()
        val command = workflow.command(job)
        val results = concurrently(4) { acceptance.accept(command) }
        assertEquals(1, results.count { it is AcceptResult.Accepted })
        assertEquals(3, results.count { it == AcceptResult.Duplicate })
        assertEquals(1, workflow.attempts(job))
    }

    /** 명령을 받기 전에 작업 행이 바뀐 상황. */
    private fun JobCommand.after(change: String): JobCommand = also {
        workflow.jdbc.sql("UPDATE jobs SET $change WHERE id = ?").param(jobId).update()
    }
}
