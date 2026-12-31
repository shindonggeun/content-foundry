package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.global.audit.AuditStore
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.eventually
import foundry.support.randomKey
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** 다른 도메인이 자기 트랜잭션에서 접수하고 앞 작업을 취소한다. 아직 부르는 코드가 없어 완성본 합성의 접수처럼 부른다. */
@PostgresApiTest
@Timeout(60)
class JobIntakePostgresTest @Autowired constructor(
    private val intake: JobIntake,
    private val service: JobService,
    private val jobs: JobStore,
    private val pauses: ProductionPauseStore,
    private val transactions: TransactionTemplate,
    private val dataSource: DataSource,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: ApplicationContext,
    outbox: OutboxStore,
    audit: AuditStore,
) {
    /** 모든 종류를 외부 효과가 있는 것으로 다룬다. Spring 빈이 아니라 트랜잭션은 부르는 쪽이 연다. */
    private val external = JobIntake(jobs, outbox, audit) { true }
    private lateinit var actor: Actor
    private lateinit var channel: UUID
    private lateinit var script: ReviewedScript
    private lateinit var revision: RevisionSummary
    private lateinit var approval: UUID

    @BeforeEach
    fun approveScript() {
        val owner = jdbc.addUser(passwords)
        actor = Actor(owner.id, owner.loginId, admin = false)
        channel = jdbc.addChannel()
        jdbc.addMember(channel, owner, "OWNER")
        script = ReviewedScript(beans, actor, channel)
        revision = script.edit()
        approval = script.decide(revision)
    }

    @Test
    fun `a job, its command and its audit are committed with the caller`() {
        val new = newJob()
        val job = checkNotNull(transactions.execute { intake.enqueue(actor.userId, new) })
        assertEquals(listOf(new.id, JobStatus.READY, 1), listOf(job.id, job.status, job.dispatchGeneration))
        assertEquals(job, intake.find(channel, new.id))
        assertEquals(
            1,
            jdbc.count(
                "jobs WHERE id = ? AND type = 'RENDER_FINAL' AND subject_type = 'REVISION' AND subject_id = ? AND script_approval_id = ?",
                new.id, revision.id, approval,
            ),
        )
        assertEquals(
            1,
            jdbc.count(
                """
                outbox_events WHERE job_id = ? AND topic_suffix = 'job.render.v1' AND event_type = 'RENDER_FINAL_REQUESTED'
                  AND partition_key = job_id::text AND dispatch_generation = 1 AND envelope->>'revisionId' = ?
                """,
                new.id, "${revision.id}",
            ),
        )
        assertEquals(listOf(emptyMap<String, String>()), audits(new.id, "JOB_REQUESTED"))
    }

    @Test
    fun `the same business key makes no second job`() {
        val input = mapOf("productionId" to "${UUID.randomUUID()}")
        val first = enqueue(input)
        val failure = assertThrows(DuplicateKeyException::class.java) { enqueue(input) }
        assertTrue("jobs_business_key" in failure.message.orEmpty(), "$failure")
        assertRows(1)
        assertEquals(first, intake.find(channel, first.id))
    }

    @ParameterizedTest
    @CsvSource("SUCCEEDED, SUCCEEDED, READY", "SUCCEEDED, READY, WAITING_DEPENDENCY", "SUCCEEDED, FAILED, WAITING_DEPENDENCY")
    fun `a job gets its command only when everything before it has succeeded`(one: JobStatus, two: JobStatus, expected: JobStatus) {
        val before = listOf(one, two).map { status -> enqueue().also { move(it, status) } }
        val job = enqueue(after = before)
        assertEquals(expected, job.status)
        assertEquals("$expected", status(job))
        assertEquals(if (expected == JobStatus.READY) 1 else 0, jdbc.count("outbox_events WHERE job_id = ?", job.id))
        assertEquals(before.map { it.id }.toSet(), dependencies(job))
        assertEquals(listOf(emptyMap<String, String>()), audits(job.id, "JOB_REQUESTED"))
    }

    /** 취소된 작업은 다시 실행되지 않아 후속 작업이 영영 열리지 않는다. */
    @Test
    fun `a job cannot wait for a cancelled job`() {
        val before = enqueue().also { move(it, JobStatus.CANCELLED) }
        assertThrows(JobStateConflictException::class.java) { enqueue(after = listOf(before)) }
        assertRows(1)
    }

    /** 없는 작업을 조용히 빼면 기다려야 할 것을 기다리지 않는다. */
    @Test
    fun `a job cannot wait for a job that is not in its channel`() {
        val other = jdbc.addChannel()
        val theirs = checkNotNull(
            transactions.execute {
                jobs.insertReady(NewJob(UUID.randomUUID(), other, JobType.DISCOVERY_RUN, mapOf("requestId" to "1"), "trace"))
            },
        )
        for (dependency in listOf(theirs.id, UUID.randomUUID())) {
            val failure = assertThrows(DataIntegrityViolationException::class.java) {
                transactions.execute { intake.enqueue(actor.userId, newJob(), setOf(dependency)) }
            }
            assertTrue("job_dependencies_depends_on_fk" in failure.message.orEmpty(), "$failure")
        }
        assertRows(0)
    }

    @Test
    fun `writes need the transaction of the caller`() {
        val job = enqueue()
        assertThrows(IllegalTransactionStateException::class.java) { intake.enqueue(actor.userId, newJob()) }
        assertThrows(IllegalTransactionStateException::class.java) {
            intake.cancelUnfinished(actor.userId, channel, listOf(job.id), "trace")
        }
        assertRows(1)
        assertEquals("READY", status(job))
    }

    @Test
    fun `nothing is left when the caller rolls back`() {
        val before = enqueue()
        transactions.executeWithoutResult {
            assertEquals(1, intake.cancelUnfinished(actor.userId, channel, listOf(before.id), "trace").size)
            intake.enqueue(actor.userId, newJob())
            it.setRollbackOnly()
        }
        assertRows(1)
        assertEquals("READY", status(before))
        assertEquals(emptyList<Any>(), audits(before.id, "JOB_CANCELLED"))
    }

    /** 정지는 앞 작업의 취소까지 함께 되돌린다. */
    @Test
    fun `nothing is left while production is paused`() {
        val before = enqueue()
        pauses.change(ProductionPause.Channel(channel), true)
        assertThrows(JobStateConflictException::class.java) {
            transactions.executeWithoutResult {
                intake.cancelUnfinished(actor.userId, channel, listOf(before.id), "trace")
                intake.enqueue(actor.userId, newJob())
            }
        }
        assertThrows(JobStateConflictException::class.java) { enqueue(after = listOf(before)) }
        assertRows(1)
        assertEquals("READY", status(before))
    }

    @ParameterizedTest
    @CsvSource(
        "WAITING_DEPENDENCY, true, true",
        "READY, true, true",
        "RETRY_WAIT, true, true",
        "AWAITING_INPUT, true, true",
        "BLOCKED, true, true",
        "RUNNING, true, false",
        "NEEDS_RECONCILIATION, false, false",
        "SUCCEEDED, false, false",
        "FAILED, false, false",
        "CANCELLED, false, false",
    )
    fun `only unfinished jobs without an unknown external result are cancelled`(
        status: JobStatus, stops: Boolean, stopsExternal: Boolean,
    ) = listOf(intake to stops, external to stopsExternal).forEach { (target, expected) ->
        val job = enqueue().also { move(it, status) }
        val before = row(job)
        val cancelled = cancel(job, target = target)
        if (!expected) {
            assertEquals(emptyList<Job>(), cancelled)
            assertEquals(before, row(job))
            assertEquals(emptyList<Any>(), audits(job.id, "JOB_CANCELLED"))
            return@forEach
        }
        assertEquals(listOf(job.id to JobStatus.CANCELLED), cancelled.map { it.id to it.status })
        assertEquals("CANCELLED", status(job))
        assertEquals(
            listOf(mapOf("from" to "$status", "to" to "CANCELLED", "generation" to "1")), audits(job.id, "JOB_CANCELLED"),
        )
        assertEquals(0, jdbc.count("job_attempts WHERE job_id = ? AND outcome IS DISTINCT FROM 'CANCELLED'", job.id))
        assertEquals(1, jdbc.count("outbox_events WHERE job_id = ?", job.id), "취소는 이벤트를 만들지 않는다")
        assertEquals(emptyList<Job>(), cancel(job, target = target), "한 번만 취소한다")
    }

    @Test
    fun `jobs of another channel and missing jobs are left alone`() {
        val mine = enqueue()
        val other = jdbc.addChannel()
        val theirs = checkNotNull(
            transactions.execute {
                jobs.insertReady(NewJob(UUID.randomUUID(), other, JobType.DISCOVERY_RUN, mapOf("requestId" to "1"), "trace"))
            },
        )
        val cancelled = cancel(mine, theirs, extra = listOf(UUID.randomUUID(), mine.id))
        assertEquals(listOf(mine.id), cancelled.map { it.id })
        assertEquals("READY", status(theirs))
        assertNull(intake.find(channel, theirs.id))
    }

    /** 뒤의 버전이 만든 종류는 읽지도 바꾸지도 않는다. */
    @Test
    fun `a job of a type this version does not know is left alone`() {
        val job = enqueue()
        change(job, "type = 'FUTURE_RUN'")
        assertNull(intake.find(channel, job.id))
        assertEquals(emptyList<Job>(), cancel(job))
        assertEquals("READY", status(job))
    }

    /**
     * 재시도는 FAILED 작업을 잠근 채 콘텐츠를 기다린다. 콘텐츠를 잠근 접수가 그 작업을 기다리면 교착이다.
     * 의존 행의 외래 키도 앞 작업의 행을 잠근다.
     */
    @Test
    fun `intake does not wait for a failed job that is being retried`() {
        val failed = enqueue().also { move(it, JobStatus.FAILED) }
        val retrying = checkNotNull(
            transactions.execute {
                jdbc.sql("SELECT id FROM contents WHERE id = ? FOR NO KEY UPDATE").param(script.content).query().listOfRows()
                val retrying = CompletableFuture.supplyAsync { retry(failed) }
                awaitWaiter()
                assertEquals(emptyList<Job>(), intake.cancelUnfinished(actor.userId, channel, listOf(failed.id), "trace"))
                intake.enqueue(actor.userId, newJob(), after = setOf(failed.id))
                retrying
            },
        )
        retrying.get(10, TimeUnit.SECONDS)
        assertEquals("READY", status(failed))
        assertEquals(1, jdbc.count("jobs WHERE channel_id = ? AND status = 'WAITING_DEPENDENCY'", channel))
    }

    /** 외부 요청을 보내는 쪽도 작업을 잠근 채 콘텐츠를 기다릴 수 있다. */
    @ParameterizedTest
    @CsvSource("RUNNING", "NEEDS_RECONCILIATION")
    fun `cancelling does not wait for an external request it cannot cancel`(status: JobStatus) {
        val job = enqueue().also { move(it, status) }
        jdbc.whileLocked(job.id, "jobs") {
            assertEquals(emptyList<Job>(), CompletableFuture.supplyAsync { cancel(job, target = external) }.get(5, TimeUnit.SECONDS))
        }
        assertEquals("$status", status(job))
    }

    /** 잠금을 기다리는 사이 바뀐 상태로 판정하고 기록한다. */
    @ParameterizedTest
    @CsvSource("RUNNING, CANCELLED", "RETRY_WAIT, CANCELLED", "FAILED, FAILED", "SUCCEEDED, SUCCEEDED")
    fun `a job that changes while waiting is judged again`(changed: JobStatus, expected: String) {
        val job = enqueue()
        val cancelling = checkNotNull(
            transactions.execute {
                move(job, changed)
                CompletableFuture.supplyAsync { cancel(job) }.also { awaitWaiter() }
            },
        )
        assertEquals(if (expected == "CANCELLED") 1 else 0, cancelling.get(10, TimeUnit.SECONDS).size)
        assertEquals(expected, status(job))
        val recorded = if (expected == "CANCELLED") listOf("$changed") else emptyList()
        assertEquals(recorded, audits(job.id, "JOB_CANCELLED").map { it["from"] })
        if (changed == JobStatus.RUNNING) {
            assertEquals(0, jdbc.count("job_attempts WHERE job_id = ? AND ended_at IS NULL", job.id), "시도도 닫힌다")
        }
    }

    @Test
    fun `cancellations of the same jobs in a different order cancel each once`() = repeat(5) {
        val made = List(6) { enqueue() }
        val cancelled = concurrently(4) { index ->
            cancel(*(if (index % 2 == 0) made else made.reversed()).toTypedArray()).map { it.id }
        }
        assertEquals(made.map { it.id }.sorted(), cancelled.flatten().sorted())
    }

    private fun newJob(input: Map<String, String> = mapOf("productionId" to "${UUID.randomUUID()}")) = NewJob(
        UUID.randomUUID(), channel, JobType.RENDER_FINAL, input, "trace-${UUID.randomUUID()}",
        JobRevision(script.content, revision.id, revision.revisionNo, approval),
    )

    private fun enqueue(
        input: Map<String, String> = mapOf("productionId" to "${UUID.randomUUID()}"), after: List<Job> = emptyList(),
    ): Job = checkNotNull(transactions.execute { intake.enqueue(actor.userId, newJob(input), after.map { it.id }.toSet()) })

    private fun dependencies(job: Job): Set<UUID> =
        jdbc.sql("SELECT depends_on_job_id FROM job_dependencies WHERE channel_id = ? AND job_id = ?")
            .params(channel, job.id).query { rs, _ -> rs.getObject(1, UUID::class.java) }.list().toSet()

    private fun cancel(vararg made: Job, extra: List<UUID> = emptyList(), target: JobIntake = intake): List<Job> =
        checkNotNull(transactions.execute { target.cancelUnfinished(actor.userId, channel, made.map { it.id } + extra, "trace") })

    private fun retry(job: Job) = service.retry(
        actor, job.id, IdempotentRequest("retryJob", randomKey(), stableHash("test")), "trace",
    ) { StoredResponse(202, "{}") }

    /** 상태만 만든다. 실행 중은 lease 와 시도가 있어야 한다. */
    private fun move(job: Job, status: JobStatus) {
        if (status == JobStatus.READY) return
        if (status != JobStatus.RUNNING) return change(job, "status = '$status'")
        transactions.executeWithoutResult {
            jobs.startAttempt(job.id, job.dispatchGeneration, "worker", Duration.ofSeconds(60), UUID.randomUUID())
        }
    }

    private fun change(job: Job, set: String) =
        assertEquals(1, jdbc.sql("UPDATE jobs SET $set WHERE id = ?").param(job.id).update())

    /** 이 트랜잭션이 다른 연결을 막을 때까지 기다린다. 조건은 다른 스레드가 보므로 연결을 먼저 꺼낸다. */
    private fun awaitWaiter() {
        val holder = DataSourceUtils.getConnection(dataSource)
        eventually { holder.blocksAnother() }
    }

    private fun status(job: Job): String = row(job)["status"].asString()

    private fun row(job: Job) = Contracts.json.readTree(
        jdbc.sql("SELECT to_jsonb(j) FROM jobs j WHERE id = ?").param(job.id).query(String::class.java).single(),
    )

    private fun audits(job: UUID, action: String): List<Map<String, String>> = jdbc
        .sql("SELECT safe_details::text FROM audit_log WHERE entity_type = 'JOB' AND entity_id = ? AND action = ? AND actor_id = ?")
        .params(job, action, actor.userId)
        .query { rs, _ -> Contracts.json.readTree(rs.getString(1)).properties().associate { it.key to it.value.asString() } }
        .list()

    /** 채널의 작업, 명령, 접수 감사가 [count] 개씩이다. */
    private fun assertRows(count: Int) = assertEquals(
        List(3) { count },
        listOf("jobs", "outbox_events", "audit_log WHERE action = 'JOB_REQUESTED'").map {
            jdbc.count("$it ${if ("WHERE" in it) "AND" else "WHERE"} channel_id = ?", channel)
        },
    )
}
