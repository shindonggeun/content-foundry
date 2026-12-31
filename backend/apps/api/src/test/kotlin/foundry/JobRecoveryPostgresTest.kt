package foundry

import foundry.domainlayer.job.adapter.`in`.kafka.readWorkflowEvent
import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.adapter.out.metrics.WorkflowStateGauges
import foundry.domainlayer.job.adapter.out.persistence.JdbcWorkflowStats
import foundry.domainlayer.job.adapter.out.persistence.RECLAIM_EXPIRED_SQL
import foundry.domainlayer.job.adapter.out.persistence.RELEASE_DUE_SQL
import foundry.domainlayer.job.adapter.out.persistence.RELEASE_WAITING_SQL
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobJoin
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.domainlayer.job.application.service.JoinResult
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.global.metrics.MetricsSettings
import foundry.support.Contracts
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.concurrently
import foundry.support.whileFailing
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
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
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** 멈춘 작업을 DB 에서 찾아 움직이는 트랜잭션. P1-06, P1-11 의 due 경합, P1-17, P1-28 */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class JobRecoveryPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val recovery: JobRecovery,
    private val stats: JdbcWorkflowStats,
    private val join: JobJoin,
    private val json: JsonMapper,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val transactions: TransactionTemplate,
) {
    enum class Scan(val run: (JobRecovery) -> List<Job>) {
        DUE(JobRecovery::releaseDueRetries),
        EXPIRED(JobRecovery::reclaimExpired),
        WAITING(JobRecovery::releaseWaiting),
    }

    @BeforeEach
    fun reset() = workflow.reset()

    /** P1-06 */
    @Test
    fun `an expired job gets a new command and its old owner can write nothing`() {
        val job = workflow.startRun()
        val old = accept(job)
        workflow.expireLease(job)
        assertEquals(listOf(job.id), recovery.reclaimExpired().map { it.id })

        val row = workflow.jobRow(job)
        assertEquals(listOf("READY", "LEASE_EXPIRED"), listOf("status", "last_error_code").map { row[it].asString() })
        assertEquals(listOf(1, 2), listOf("attempt", "dispatch_generation").map { row[it].asInt() })
        assertTrue(listOf("lease_token", "lease_until", "worker_id").all { row[it].isNull })
        assertEquals(listOf("LEASE_EXPIRED"), workflow.outcomes(job))
        assertEquals(List(2) { "DISCOVERY_RUN_REQUESTED" }, workflow.outbox(job))
        assertNewCommand(job, generation = 2)

        val before = state(job)
        assertFalse(completion.heartbeat(old))
        assertFalse(completion.succeed(old))
        assertNull(completion.fail(old, PermanentJobException("STALE_OWNER")))
        val late = workflow.command(job).copy(eventId = UUID.randomUUID())
        assertEquals(AcceptResult.Ignored(IgnoreReason.STALE_GENERATION), acceptance.accept(late))
        assertEquals(before, state(job))
        assertEquals(2, accept(job, generation = 2).attempt)
    }

    /** P1-06 의 최대 시도 */
    @Test
    fun `an expired job without attempts left fails and is not dispatched again`() {
        val job = workflow.startRun()
        workflow.change(job, "max_attempts = 1")
        accept(job)
        workflow.expireLease(job)
        assertEquals(listOf(job.id), recovery.reclaimExpired().map { it.id })
        val row = workflow.jobRow(job)
        assertEquals(listOf("FAILED", "LEASE_EXPIRED"), listOf("status", "last_error_code").map { row[it].asString() })
        assertEquals(1, row["dispatch_generation"].asInt(), "낸 적 없는 명령의 번호를 만들지 않는다")
        assertEquals(listOf("LEASE_EXPIRED"), workflow.outcomes(job))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED", "JOB_FAILED"), workflow.outbox(job))
        val event = Contracts.json.readTree(workflow.envelope(workflow.resultId(job, "JOB_FAILED")))
        assertEquals(1, event["dispatchGeneration"].asInt())
        assertTrue(event["causationId"].isNull)
        assertEquals(emptyList<Job>(), recovery.reclaimExpired())
    }

    /** P1-17. 응답을 잃었거나, 적기 전에 worker 가 죽었다. 명령이 나오는 대로 모두 실행해도 요청은 하나뿐이다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a request with an unknown result is never sent again by itself`(recorded: Boolean) {
        val job = workflow.startRun()
        val external = ExternalJob(job)
        val provider = FakeProvider(FakeProvider.Scenario.LOSE_RESPONSE)
        external.runCommands(provider, recorded)
        workflow.expireLease(job)
        repeat(2) {
            external.recover()
            external.runCommands(provider, recorded)
        }
        assertEquals(listOf("${job.id}:1"), external.submitted)
        val row = workflow.jobRow(job)
        assertEquals("NEEDS_RECONCILIATION", row["status"].asString())
        assertEquals(if (recorded) "UNCLASSIFIED_ERROR" else "LEASE_EXPIRED", row["last_error_code"].asString())
        assertEquals(1, row["dispatch_generation"].asInt())
        assertEquals(listOf(if (recorded) "OUTCOME_UNKNOWN" else "LEASE_EXPIRED"), workflow.outcomes(job))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED"), workflow.outbox(job))
    }

    /** 거절은 접수되지 않은 것이 확실하다. 새 키로 다시 보내고, 접수된 뒤에는 더 보내지 않는다. */
    @Test
    fun `a rejected request is sent again under a new key and accepted once`() {
        val job = workflow.startRun()
        val external = ExternalJob(job)
        external.runCommands(FakeProvider(FakeProvider.Scenario.REJECT))
        assertEquals("RETRY_WAIT", workflow.status(job))
        val provider = FakeProvider()
        repeat(3) {
            external.recover()
            external.runCommands(provider)
        }
        assertEquals(listOf("${job.id}:1", "${job.id}:2"), external.submitted)
        assertNotNull(provider.find("${job.id}:2"))
        assertEquals("SUCCEEDED", workflow.status(job))
        assertEquals(listOf("RETRYABLE_ERROR", "SUCCEEDED"), workflow.outcomes(job))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED", "DISCOVERY_RUN_REQUESTED", "JOB_SUCCEEDED"), workflow.outbox(job))
    }

    @Test
    fun `a job with a live lease is left alone`() {
        val job = workflow.startRun()
        val running = accept(job)
        val before = state(job)
        assertEquals(emptyList<Job>(), recovery.reclaimExpired())
        assertEquals(before, state(job))
        assertTrue(completion.succeed(running))
    }

    /** P5-05, P5-07. 만료 대기 수는 현재값이고 회수 수는 커밋된 작업의 누계다. */
    @Test
    fun `lease metrics distinguish live and expired jobs without recounting on the next scan`() {
        val registry = SimpleMeterRegistry()
        val gauges = WorkflowStateGauges(
            MetricsSettings(0, "127.0.0.1", listOf("localhost"), Duration.ofSeconds(15)), registry, stats::read,
        )
        val scan = JobMetrics(registry).reclaiming(recovery::reclaimExpired)
        fun assertLeases(expired: Double, reclaimed: Double) {
            gauges.sample()
            val pending = registry.get("foundry.jobs.lease.expired").tag("job_type", "discovery_run").gauge()
            assertEquals(mapOf("job_type" to "discovery_run"), pending.id.tags.associate { it.key to it.value })
            assertEquals(expired, pending.value())
            val counters = registry.get("foundry.job.lease.reclaimed").counters()
            assertEquals(reclaimed, counters.single { it.id.getTag("result") == "ready" &&
                it.id.getTag("job_type") == "discovery_run" }.count())
            assertEquals(reclaimed, counters.sumOf { it.count() })
        }

        val live = workflow.startRun()
        val owner = accept(live)
        val before = state(live)
        assertEquals(emptyList<Job>(), scan())
        assertLeases(expired = 0.0, reclaimed = 0.0)

        val expired = stuck(Scan.EXPIRED)
        assertLeases(expired = 1.0, reclaimed = 0.0)
        assertEquals(listOf(expired.id), scan().map { it.id })
        assertLeases(expired = 0.0, reclaimed = 1.0)
        assertEquals(emptyList<Job>(), scan())
        assertLeases(expired = 0.0, reclaimed = 1.0)
        assertEquals(listOf("LEASE_EXPIRED"), workflow.outcomes(expired))
        assertEquals(before, state(live))
        assertTrue(completion.succeed(owner))
    }

    /** P1-11 */
    @Test
    fun `a retry does not start before its time`() {
        val job = stuck(Scan.DUE)
        workflow.change(job, "next_run_at = clock_timestamp() + INTERVAL '1 hour'")
        val before = state(job)
        assertEquals(emptyList<Job>(), recovery.releaseDueRetries())
        assertEquals(before, state(job))

        workflow.makeDue(job)
        assertEquals(listOf(job.id), recovery.releaseDueRetries().map { it.id })
        assertNewCommand(job, generation = 2)
        assertEquals(2, accept(job, generation = 2).attempt)
    }

    /** 다른 트랜잭션이 잡은 작업은 기다리지 않고 지나가고, 놓은 뒤에는 함께 찾아도 하나만 바꾼다. */
    @ParameterizedTest
    @EnumSource(Scan::class)
    fun `a job is moved once however many processes look for it`(scan: Scan) {
        val job = stuck(scan)
        val before = state(job)
        workflow.whileLocked(job.id) { assertEquals(List(4) { emptyList<Job>() }, concurrently(4) { scan.run(recovery) }) }
        assertEquals(before, state(job))

        val moved = concurrently(4) { scan.run(recovery) }.flatten()
        assertEquals(listOf(job.id), moved.map { it.id })
        val generation = if (scan == Scan.WAITING) 1 else 2
        assertEquals(generation, workflow.jobRow(job)["dispatch_generation"].asInt())
        assertNewCommand(job, generation)
        assertEquals(emptyList<Job>(), scan.run(recovery))
    }

    /** 한 묶음보다 많은 작업을 넷이 나눈다. 두 번 바뀐 작업은 generation 이 하나 더 크다. */
    @ParameterizedTest
    @EnumSource(Scan::class)
    fun `processes share the jobs without overlap`(scan: Scan) {
        val jobs = List(JobRecovery.BATCH_SIZE + 5) { stuck(scan) }
        val moved = concurrently(4) { generateSequence { scan.run(recovery).ifEmpty { null } }.flatten().toList() }.flatten()
        assertEquals(jobs.map { "${it.id}" }.sorted(), moved.map { "${it.id}" }.sorted())
        val generation = if (scan == Scan.WAITING) 1 else 2
        assertEquals(setOf(generation), jobs.map { workflow.jobRow(it)["dispatch_generation"].asInt() }.toSet())
        assertEquals(setOf(generation), jobs.map { workflow.outbox(it).size }.toSet())
    }

    /** 새 버전이 넣은 종류를 이전 버전의 orchestrator 가 만난다. */
    @ParameterizedTest
    @EnumSource(Scan::class)
    fun `a job type this build does not know is left alone and blocks nothing`(scan: Scan) {
        val (unknown, known) = List(2) { stuck(scan) }
        workflow.change(unknown, "type = 'FUTURE_TYPE'")
        val before = state(unknown)
        assertEquals(listOf(known.id), scan.run(recovery).map { it.id })
        assertEquals(before, state(unknown))
    }

    @ParameterizedTest
    @EnumSource(Scan::class)
    fun `a scan that fails halfway leaves nothing and names the job`(scan: Scan, output: CapturedOutput) {
        val job = stuck(scan)
        val before = state(job)
        workflow.jdbc.whileFailing("INSERT", "outbox_events", "NEW.job_id = '${job.id}'") {
            assertThrows(Exception::class.java) { scan.run(recovery) }
        }
        assertEquals(before, state(job))
        val errors = output.all.lines().filter { " ERROR " in it }
        assertTrue("jobId=${job.id}" in errors.single(), errors.toString())
        assertFalse("failure for test" in output.all, "예외 메시지에는 행의 값이 섞일 수 있다")
        assertEquals(listOf(job.id), scan.run(recovery).map { it.id })
    }

    /** 어긋난 작업 하나에 묶음을 되돌리면 다른 작업까지 영영 회수하지 못한다. */
    @Test
    fun `a job whose attempt is already closed is reclaimed and reported`(output: CapturedOutput) {
        val (broken, sound) = List(2) { stuck(Scan.EXPIRED) }
        workflow.jdbc.sql("UPDATE job_attempts SET ended_at = clock_timestamp(), outcome = 'SUCCEEDED' WHERE job_id = ?")
            .param(broken.id).update()
        assertEquals(setOf(broken.id, sound.id), recovery.reclaimExpired().map { it.id }.toSet())
        assertEquals(listOf("READY", "READY"), listOf(broken, sound).map(workflow::status))
        assertEquals(listOf(listOf("SUCCEEDED"), listOf("LEASE_EXPIRED")), listOf(broken, sound).map(workflow::outcomes))
        val errors = output.all.lines().filter { " ERROR " in it }
        assertTrue("jobIds=[${broken.id}]" in errors.single(), errors.toString())
    }

    /** P1-28. 두 결과 이벤트가 모두 사라졌다. 뒤늦게 와도 다시 열지 않는다. */
    @Test
    fun `a job whose result events were lost opens after the grace period`() {
        val dag = workflow.startDag()
        val events = listOf(dag.a, dag.b).map(::finish)
        val before = state(dag.next)
        assertEquals(emptyList<Job>(), recovery.releaseWaiting(), "방금 끝났으면 이벤트를 기다린다")
        workflow.finishedAgo(dag.a, minutes = 10)
        assertEquals(emptyList<Job>(), recovery.releaseWaiting(), "마지막에 끝난 것부터 센다")
        assertEquals(before, state(dag.next))

        workflow.finishedAgo(dag.b, minutes = 6)
        assertEquals(listOf(dag.next.id), recovery.releaseWaiting().map { it.id })
        assertNewCommand(dag.next, generation = 1)
        assertEquals(List(2) { JoinResult.Released(emptyList()) }, events.map(join::handle))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED"), workflow.outbox(dag.next))
        assertEquals(1, accept(dag.next).attempt)
    }

    @Test
    fun `a job opened by its event is not opened again`() {
        val dag = workflow.startDag()
        listOf(dag.a, dag.b).map(::finish).forEach(join::handle)
        listOf(dag.a, dag.b).forEach { workflow.finishedAgo(it, minutes = 10) }
        assertEquals(emptyList<Job>(), recovery.releaseWaiting())
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED"), workflow.outbox(dag.next))
    }

    @ParameterizedTest
    @ValueSource(strings = ["READY", "FAILED", "CANCELLED", "NEEDS_RECONCILIATION"])
    fun `a job keeps waiting while one dependency has not succeeded`(status: String) {
        val dag = workflow.startDag()
        finish(dag.a)
        workflow.finishedAgo(dag.a, minutes = 10)
        workflow.change(dag.b, "status = '$status', updated_at = clock_timestamp() - INTERVAL '10 minutes'")
        assertEquals(emptyList<Job>(), recovery.releaseWaiting())
        assertEquals("WAITING_DEPENDENCY", workflow.status(dag.next))
    }

    /** 의존 행을 아직 넣지 않았거나 잘못 만든 작업이다. */
    @Test
    fun `a waiting job without dependencies is not opened`() {
        val job = workflow.startRun()
        workflow.change(job, "status = 'WAITING_DEPENDENCY'")
        assertEquals(emptyList<Job>(), recovery.releaseWaiting())
    }

    /** 끝난 작업이 쌓여도 5초마다 도는 두 스캔은 대상만 읽고, 결합 스캔은 테이블을 한 번만 훑는다. */
    @Test
    fun `scans do not walk the whole table in index order`() {
        Scan.entries.forEach(::stuck)
        workflow.jdbc.sql(
            """
            INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, status, trace_id)
            SELECT id, channel_id, subject_type, subject_id, 0, type, encode(sha256(id::text::bytea), 'hex'), 'SUCCEEDED', 'trace'
            FROM (SELECT channel_id, subject_type, subject_id, type FROM jobs LIMIT 1) one,
                LATERAL (SELECT gen_random_uuid() AS id FROM generate_series(1, 5000)) done
            """,
        ).update()
        workflow.jdbc.sql("ANALYZE jobs").update()
        val indexes = mapOf(RELEASE_DUE_SQL to "jobs_retry_due_idx", RECLAIM_EXPIRED_SQL to "jobs_lease_expiry_idx")
        (indexes.keys + RELEASE_WAITING_SQL).forEach { sql ->
            val plan = workflow.jdbc.sql("EXPLAIN $sql")
                .params(mapOf("types" to "DISCOVERY_RUN", "externalTypes" to "", "limit" to 20, "graceMillis" to 300_000))
                .query { rs, _ -> rs.getString(1) }.list()
            val text = plan.joinToString("\n")
            // 인덱스 스캔의 다음 줄에 범위 조건이 없으면 인덱스 전체를 읽는다
            val unbounded = (plan + "").zipWithNext().filter { (line, detail) -> "Scan using" in line && "Index Cond" !in detail }
            assertEquals(emptyList<Pair<String, String>>(), unbounded, text)
            assertFalse("Sort" in text, text)
            indexes[sql]?.let { index ->
                assertTrue("Index Scan using $index" in text, text)
                assertFalse("Seq Scan on jobs" in text, text)
            }
        }
    }

    /** 외부 효과가 있는 종류의 실행과 복구. 앱에는 그런 종류가 아직 없다. */
    private inner class ExternalJob(private val job: Job) {
        private val completion = JobCompletion(jobs, outbox, Duration.ofSeconds(60)) { true }
        private val recovery = JobRecovery(jobs, outbox, joinGrace = Duration.ZERO) { true }

        /** 공급사에 보낸 요청의 키. */
        val submitted = mutableListOf<String>()

        /** 지금까지 나온 명령을 모두 실행한다. 이미 처리한 명령은 수락이 거른다. [record] 가 false 면 적기 전에 죽은 것이다. */
        fun runCommands(provider: FakeProvider, record: Boolean = true) =
            workflow.commands(job).map(acceptance::accept).filterIsInstance<AcceptResult.Accepted>().map { it.job }.forEach { running ->
                val request = ProviderRequest("${running.id}:${running.generation}", ImageInput("바다", 1080, 1920), Instant.EPOCH)
                submitted += request.requestKey
                val failure = runCatching { provider.submit(provider.prepare(request)) }.exceptionOrNull()
                if (record) assertEquals(true, transactions.execute { end(running, failure) })
            }

        private fun end(running: AcceptedJob, failure: Throwable?) = when (failure) {
            null -> completion.succeed(running)
            is ProviderRejectedException ->
                completion.fail(running, RetryableJobException("PROVIDER_REJECTED", failure.retryAfter, failure)) != null
            else -> completion.fail(running, failure) != null
        }

        fun recover() {
            workflow.makeDue(job)
            Scan.entries.forEach { scan -> transactions.execute { scan.run(recovery) } }
        }
    }

    /** [scan] 이 움직여야 하는 작업. */
    private fun stuck(scan: Scan): Job = when (scan) {
        Scan.DUE -> workflow.startRun().also {
            checkNotNull(completion.fail(accept(it), RetryableJobException("PROVIDER_BUSY")))
            workflow.makeDue(it)
        }
        Scan.EXPIRED -> workflow.startRun().also {
            accept(it)
            workflow.expireLease(it)
        }
        Scan.WAITING -> workflow.startDag().run {
            listOf(a, b).forEach {
                finish(it)
                workflow.finishedAgo(it, minutes = 10)
            }
            next
        }
    }

    /** 바꾼 시각에 원인 이벤트 없이 낸 새 명령이다. */
    private fun assertNewCommand(job: Job, generation: Int) {
        val command = Contracts.json.readTree(workflow.envelope(workflow.eventId(job, generation)))
        assertEquals(generation, command["dispatchGeneration"].asInt())
        assertTrue(command["causationId"].isNull)
        val changed = OffsetDateTime.parse(workflow.jobRow(job)["updated_at"].asString())
        assertEquals(changed.toInstant(), OffsetDateTime.parse(command["occurredAt"].asString()).toInstant())
        if (generation > 1) assertNotEquals(workflow.eventId(job, generation - 1), workflow.eventId(job, generation))
    }

    private fun accept(job: Job, generation: Int = 1): AcceptedJob =
        (acceptance.accept(workflow.command(job, generation)) as AcceptResult.Accepted).job

    private fun finish(job: Job) = run {
        check(completion.succeed(accept(job)))
        json.readWorkflowEvent(workflow.envelope(workflow.resultId(job)))
    }

    /** 복구가 바꿀 수 있는 모든 행. */
    private fun state(job: Job) = listOf(workflow.jobRow(job), workflow.outcomes(job), workflow.outbox(job))
}
