package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobProblem
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.support.Contracts
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.concurrently
import foundry.support.count
import foundry.support.eventually
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** lease 를 가진 실행만 heartbeat, 완료, 실패를 쓴다. P1-08 과 P1-11 의 시도 소진 */
@WorkflowTest
class JobCompletionPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val recovery: JobRecovery,
    private val dataSource: DataSource,
    private val transactions: TransactionTemplate,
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

    /** 산출물을 저장하는 handler 는 이 잠금이 자기 트랜잭션의 커밋까지 가는 것에 기댄다. */
    @Test
    fun `heartbeat joins the transaction of its caller`() {
        val job = workflow.startRun()
        val running = accept(job)
        transactions.executeWithoutResult {
            assertTrue(completion.heartbeat(running))
            val sql = "SELECT 1 FROM jobs WHERE id = '${job.id}' FOR NO KEY UPDATE SKIP LOCKED"
            dataSource.connection.use { other -> assertFalse(other.createStatement().executeQuery(sql).next()) }
        }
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
        workflow.expireLease(job)
        recovery.reclaimExpired()
        val current = accept(job, generation = 2)
        assertRefused(job, old)

        assertTrue(completion.heartbeat(current))
        assertTrue(completion.succeed(current))
        assertRefused(job, old)
        assertRefused(job, current)
        val result = Contracts.json.readTree(workflow.envelope(workflow.resultId(job)))
        assertEquals(2, result["dispatchGeneration"].asInt())
        assertEquals("${current.commandEventId}", result["causationId"].asString())
        assertEquals(listOf("LEASE_EXPIRED", "SUCCEEDED"), workflow.outcomes(job))
        assertTrue(workflow.jobRow(job)["last_error_code"].isNull, "성공하면 앞의 오류를 지운다")
    }

    /** P1-11. 결과가 확실한 실패는 시도가 남아도 끝낸다. */
    @Test
    fun `a permanent failure ends the job at once`() {
        val job = workflow.startRun()
        assertNotNull(completion.fail(accept(job), PermanentJobException("INPUT_REJECTED")))
        assertFailed(job, generation = 1, code = "INPUT_REJECTED")
        assertEquals(listOf("PERMANENT_ERROR"), workflow.outcomes(job))
    }

    /** P3-59. 고칠 곳을 나눠 적은 실패에만 남고, 한도까지 적어도 DB 가 받는다. */
    @Test
    fun `a failed attempt keeps its problems`() {
        fun failed(vararg problems: JobProblem): String? {
            val job = workflow.startRun()
            assertNotNull(completion.fail(accept(job), PermanentJobException("INPUT_REJECTED", problems = problems.toList())))
            return workflow.jdbc.sql("SELECT coalesce(problems::text, 'NULL') FROM job_attempts WHERE job_id = ?")
                .param(job.id).query(String::class.java).single()
        }
        assertEquals("NULL", failed())
        val missing = JobProblem("SCENE_VOICE_MISSING", 3)
        assertEquals(
            """[{"code": "VIDEO_SILENT", "sceneNo": null}, {"code": "SCENE_VOICE_MISSING", "sceneNo": 3}]""",
            failed(missing, JobProblem("VIDEO_SILENT"), missing),
        )
        assertEquals(200, Contracts.json.readTree(failed(*Array(201) { JobProblem("A".repeat(64), it + 1) })).size())
    }

    /** P1-11 */
    @Test
    fun `a retryable failure waits longer each time and ends when no attempts are left`() {
        val job = workflow.startRun()
        val waits = (1..3).map { generation ->
            val running = accept(job, generation)
            assertNotNull(completion.fail(running, RetryableJobException("PROVIDER_BUSY")))
            assertRefused(job, running)
            if (generation == 3) return@map null
            val row = workflow.jobRow(job)
            assertEquals(listOf("RETRY_WAIT", "PROVIDER_BUSY"), listOf("status", "last_error_code").map { row[it].asString() })
            assertEquals(listOf(generation, generation), listOf("attempt", "dispatch_generation").map { row[it].asInt() })
            assertTrue(listOf("lease_token", "lease_until", "worker_id").all { row[it].isNull })
            val wait = waitSeconds(job)
            workflow.makeDue(job)
            assertEquals(listOf(job.id), recovery.releaseDueRetries().map { it.id })
            wait
        }
        assertEquals(listOf(10, 30, null), waits)
        assertFailed(job, generation = 3, code = "PROVIDER_BUSY")
        assertEquals(List(3) { "RETRYABLE_ERROR" }, workflow.outcomes(job))
        assertEquals(3, workflow.jdbc.count("job_attempts WHERE job_id = ? AND error_code = 'PROVIDER_BUSY'", job.id))
        assertEquals(List(3) { "DISCOVERY_RUN_REQUESTED" } + "JOB_FAILED", workflow.outbox(job))
        workflow.change(job, "next_run_at = CURRENT_TIMESTAMP")
        assertEquals(emptyList<Job>(), recovery.releaseDueRetries())
    }

    @Test
    fun `a provider can ask for a longer wait`() {
        val job = workflow.startRun()
        assertNotNull(completion.fail(accept(job), RetryableJobException("PROVIDER_BUSY", Duration.ofMinutes(7))))
        assertEquals(420, waitSeconds(job))
    }

    /** 다시 시도하기로 한 기록이 그 상태와 어긋나지 않는다. 시도를 다 썼거나 lease 를 잃었으면 다시 시도하지 않는다. */
    @Test
    fun `what goes with a retry is written only together with it`() {
        val job = workflow.startRun()
        fun JobCompletion.retry(running: AcceptedJob, write: () -> Unit) =
            fail(running, RetryableJobException("PROVIDER_BUSY", onRetry = write))
        fun note() = workflow.jdbc.sql("UPDATE channels SET slug = slug || '-r' WHERE id = ?").param(job.channelId).update()
        fun notes() = workflow.jdbc.count("channels WHERE id = ? AND slug LIKE '%-r'", job.channelId)

        val first = accept(job)
        val before = state(job)
        assertThrows(IllegalStateException::class.java) { completion.retry(first) { note(); error("쓰지 못함") } }
        assertEquals(before to 0, state(job) to notes())
        assertEquals(JobStatus.RETRY_WAIT, completion.retry(first) { note() })
        assertEquals(1, notes())
        assertNull(completion.retry(first) { error("lease 를 잃었는데 불렀다") })

        listOf(2, 3).forEach { generation ->
            workflow.makeDue(job)
            recovery.releaseDueRetries()
            val status = completion.retry(accept(job, generation)) { check(generation == 2) { "시도를 다 썼는데 불렀다" } }
            assertEquals(if (generation == 2) JobStatus.RETRY_WAIT else JobStatus.FAILED, status)
        }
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
    fun `a failure that is recorded halfway leaves the job running`(event: String, table: String) {
        val job = workflow.startRun()
        val running = accept(job)
        val before = state(job)
        workflow.jdbc.whileFailing(event, table, "NEW.job_id = '${job.id}'") {
            assertThrows(Exception::class.java) { completion.fail(running, PermanentJobException("INPUT_REJECTED")) }
        }
        assertEquals(before, state(job))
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
    @CsvSource("true, SUCCEED", "true, FAIL", "true, HEARTBEAT", "false, SUCCEED", "false, FAIL", "false, HEARTBEAT")
    fun `a lease that expires while waiting for the row is refused`(changed: Boolean, write: Write) {
        val job = workflow.startRun()
        val running = accept(job)
        workflow.jdbc.sql("UPDATE jobs SET lease_until = clock_timestamp() + INTERVAL '3 seconds' WHERE id = ?")
            .param(job.id).update()
        Executors.newSingleThreadExecutor().use { executor ->
            val written = workflow.whileLocked(job.id) { holder ->
                val writing = executor.submit(Callable { write(running, write) })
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

    /** lease 를 가진 실행이 쓰는 것. */
    enum class Write { HEARTBEAT, SUCCEED, FAIL }

    private fun write(owner: AcceptedJob, write: Write): Boolean = when (write) {
        Write.HEARTBEAT -> completion.heartbeat(owner)
        Write.SUCCEED -> completion.succeed(owner)
        Write.FAIL -> completion.fail(owner, PermanentJobException("STALE_OWNER")) != null
    }

    private fun accept(job: Job, generation: Int = 1): AcceptedJob =
        (acceptance.accept(workflow.command(job, generation)) as AcceptResult.Accepted).job

    private fun assertRefused(job: Job, owner: AcceptedJob) {
        val before = state(job)
        Write.entries.forEach { assertFalse(write(owner, it), "$it") }
        assertEquals(before, state(job))
    }

    /** 끝난 작업과 결과 이벤트가 같은 값을 갖는다. */
    private fun assertFailed(job: Job, generation: Int, code: String) {
        val row = workflow.jobRow(job)
        assertEquals(listOf("FAILED", code), listOf("status", "last_error_code").map { row[it].asString() })
        assertEquals(generation, row["dispatch_generation"].asInt())
        assertTrue(listOf("lease_token", "lease_until", "worker_id").all { row[it].isNull })
        val event = Contracts.json.readTree(workflow.envelope(workflow.resultId(job, "JOB_FAILED")))
        assertEquals("${workflow.eventId(job, generation)}", event["causationId"].asString(), "이 실행을 시작한 명령")
        assertEquals(generation, event["dispatchGeneration"].asInt())
        assertEquals(instant(row["updated_at"].asString()), instant(event["occurredAt"].asString()))
    }

    /** 한 문장에서 적은 두 시각의 차이라 반올림하면 간격과 같다. */
    private fun waitSeconds(job: Job): Int =
        workflow.jdbc.sql("SELECT round(extract(epoch FROM next_run_at - updated_at)) FROM jobs WHERE id = ?")
            .param(job.id).query(Int::class.java).single()

    /** 완료가 바꿀 수 있는 모든 행. */
    private fun state(job: Job) = listOf(workflow.jobRow(job), workflow.outcomes(job), workflow.outbox(job))

    private fun instant(value: String) = OffsetDateTime.parse(value).toInstant()
}
