package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.concurrently
import foundry.support.count
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** 수락 트랜잭션이 남기는 행. */
@WorkflowTest
class JobAcceptancePostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
) {
    @BeforeEach
    fun reset() = workflow.reset()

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
