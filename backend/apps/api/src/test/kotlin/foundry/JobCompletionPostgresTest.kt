package foundry

import foundry.application.job.AcceptResult
import foundry.application.job.AcceptedJob
import foundry.application.job.Job
import foundry.application.job.JobAcceptance
import foundry.application.job.JobCompletion
import foundry.support.Contracts
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.concurrently
import foundry.support.count
import foundry.support.eventually
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import java.time.OffsetDateTime
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** lease 를 가진 실행만 heartbeat 와 완료를 쓴다. P1-08 */
@WorkflowTest
class JobCompletionPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val dataSource: DataSource,
) {
    @BeforeEach
    fun reset() = workflow.reset()

    @Test
    fun `completion closes the job and its attempt and records one result`() {
        val job = workflow.startRun()
        val running = accept(job)
        assertTrue(completion.succeed(running))

        val row = workflow.jobRow(job)
        assertEquals("SUCCEEDED", row["status"].asString())
        assertTrue(listOf("lease_token", "lease_until", "worker_id").all { row[it].isNull })
        assertEquals(
            1,
            workflow.jdbc.count(
                "job_attempts WHERE job_id = ? AND outcome = 'SUCCEEDED' AND ended_at BETWEEN started_at AND clock_timestamp()",
                job.id,
            ),
        )
        assertEquals(
            1,
            workflow.jdbc.count(
                """
                outbox_events WHERE event_id = ? AND topic_suffix = 'workflow.events.v1' AND partition_key = ?
                  AND dispatch_generation = 1 AND status = 'PENDING'
                """,
                workflow.resultId(job), job.channelId.toString(),
            ),
        )
        val event = Contracts.json.readTree(workflow.envelope(workflow.resultId(job)))
        assertEquals("${workflow.eventId(job)}", event["causationId"].asString(), "이 실행을 시작한 명령")
        assertEquals(instant(row["updated_at"].asString()), instant(event["occurredAt"].asString()))
    }

    @Test
    fun `heartbeat moves the lease forward and nothing else`() {
        val job = workflow.startRun()
        val running = accept(job)
        workflow.jdbc.sql("UPDATE jobs SET lease_until = clock_timestamp() + INTERVAL '5 seconds' WHERE id = ?")
            .param(job.id).update()
        val before = workflow.jobRow(job)
        assertTrue(completion.heartbeat(running))
        val after = workflow.jobRow(job)
        val moved = after.propertyNames().filter { after[it] != before[it] }
        assertEquals(listOf("lease_until"), moved)
        val rest = "jobs WHERE id = ? AND lease_until - clock_timestamp() BETWEEN INTERVAL '30 seconds' AND INTERVAL '60 seconds'"
        assertEquals(1, workflow.jdbc.count(rest, job.id))
    }

    /** 산출물처럼 작업을 참조하는 행을 넣는 트랜잭션은 외래 키 검사로 이 잠금을 잡는다. */
    @Test
    fun `heartbeat does not wait for a transaction that only refers to the job`() {
        val job = workflow.startRun()
        val running = accept(job)
        assertTrue(workflow.whileLocked(job.id, "KEY SHARE") { completion.heartbeat(running) })
    }

    /** 서버가 응답 없이 멈추면 쿼리 제한은 듣지 않고 소켓 제한만 남는다. */
    @Test
    fun `connections do not wait forever for a silent database`() =
        assertEquals(15_000, dataSource.connection.use { it.networkTimeout })

    /** P1-08 */
    @Test
    fun `the previous owner cannot write after another worker took the job over`() {
        val job = workflow.startRun()
        val old = accept(job)
        val current = workflow.takeOver(old)
        assertRefused(job, old)

        assertTrue(completion.heartbeat(current))
        assertTrue(completion.succeed(current))
        assertRefused(job, old)
        assertRefused(job, current)
        val result = Contracts.json.readTree(workflow.envelope(workflow.resultId(job)))
        assertEquals(2, result["dispatchGeneration"].asInt())
        assertEquals("${current.commandEventId}", result["causationId"].asString())
        assertEquals(listOf("LEASE_EXPIRED", "SUCCEEDED"), outcomes(job))
    }

    /** 조건을 하나씩만 어긴다. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "lease_token = gen_random_uuid()",
            "dispatch_generation = dispatch_generation + 1",
            "lease_until = clock_timestamp()",
            "status = 'CANCELLED', lease_token = NULL, lease_until = NULL, worker_id = NULL",
        ],
    )
    fun `an owner that lost one part of its lease cannot write`(change: String) {
        val job = workflow.startRun()
        val running = accept(job)
        workflow.jdbc.sql("UPDATE jobs SET $change WHERE id = ?").param(job.id).update()
        assertRefused(job, running)
    }

    @Test
    fun `completions at once are recorded once`() {
        val job = workflow.startRun()
        val running = accept(job)
        val results = concurrently(4) { completion.succeed(running) }
        assertEquals(1, results.count { it })
        assertRefused(job, running)
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED", "JOB_SUCCEEDED"), workflow.outbox(job))
    }

    @ParameterizedTest
    @CsvSource("INSERT, outbox_events", "UPDATE, job_attempts")
    fun `a completion that fails halfway leaves the job running`(event: String, table: String) {
        val job = workflow.startRun()
        val running = accept(job)
        val before = state(job)
        workflow.jdbc.whileFailing(event, table, "NEW.job_id = '${job.id}'") {
            assertThrows(Exception::class.java) { completion.succeed(running) }
        }
        assertEquals(before, state(job))
        assertTrue(completion.succeed(running), "lease 가 남아 있으면 다시 끝낼 수 있다")
    }

    /** 시도가 이미 닫혀 있으면 상태만 성공으로 바꾸지 않는다. */
    @Test
    fun `a job without an open attempt is not completed`() {
        val job = workflow.startRun()
        val running = accept(job)
        workflow.jdbc.sql("UPDATE job_attempts SET ended_at = clock_timestamp(), outcome = 'LEASE_EXPIRED' WHERE job_id = ?")
            .param(job.id).update()
        val before = state(job)
        assertThrows(IllegalStateException::class.java) { completion.succeed(running) }
        assertEquals(before, state(job))
    }

    /**
     * 행 잠금을 기다리는 동안 lease 가 만료된다. 잠근 쪽이 행을 바꾸고 끝난 경우와 잠그기만 한 경우를 모두 본다.
     * PostgreSQL 은 행이 바뀌었을 때만 UPDATE 의 조건을 다시 검사한다.
     */
    @ParameterizedTest
    @CsvSource("true, true", "true, false", "false, true", "false, false")
    fun `a lease that expires while waiting for the row is refused`(changed: Boolean, complete: Boolean) {
        val job = workflow.startRun()
        val running = accept(job)
        workflow.jdbc.sql("UPDATE jobs SET lease_until = clock_timestamp() + INTERVAL '3 seconds' WHERE id = ?")
            .param(job.id).update()
        Executors.newSingleThreadExecutor().use { executor ->
            val written = workflow.whileLocked(job.id) { holder ->
                val writing = executor.submit(
                    Callable { if (complete) completion.succeed(running) else completion.heartbeat(running) },
                )
                workflow.awaitBlocked(holder, 1)
                holder.createStatement().use { statement ->
                    if (changed) statement.executeUpdate("UPDATE jobs SET lease_until = clock_timestamp() WHERE id = '${job.id}'")
                    val expired = "SELECT clock_timestamp() > lease_until FROM jobs WHERE id = '${job.id}'"
                    eventually { statement.executeQuery(expired).use { it.next() && it.getBoolean(1) } }
                }
                assertFalse(writing.isDone)
                writing
            }
            assertFalse(written.get(10, TimeUnit.SECONDS))
        }
        assertEquals("RUNNING", workflow.status(job))
        assertRefused(job, running)
    }

    private fun accept(job: Job): AcceptedJob = (acceptance.accept(workflow.command(job)) as AcceptResult.Accepted).job

    private fun assertRefused(job: Job, owner: AcceptedJob) {
        val before = state(job)
        assertFalse(completion.heartbeat(owner))
        assertFalse(completion.succeed(owner))
        assertEquals(before, state(job))
    }

    /** 완료가 바꿀 수 있는 모든 행. */
    private fun state(job: Job) = listOf(workflow.jobRow(job), outcomes(job), workflow.outbox(job))

    private fun outcomes(job: Job): List<String?> =
        workflow.jdbc.sql("SELECT outcome FROM job_attempts WHERE job_id = ? ORDER BY attempt_no").param(job.id)
            .query { rs, _ -> rs.getString(1) }.list()

    private fun instant(value: String) = OffsetDateTime.parse(value).toInstant()
}
