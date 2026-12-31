package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.budget.application.service.BudgetRefusal
import foundry.domainlayer.connection.application.service.AccessRefusal
import foundry.domainlayer.job.adapter.out.persistence.autoPauseSql
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AutoPauseCause
import foundry.domainlayer.job.domain.model.AutoPauseReason
import foundry.domainlayer.job.domain.model.AutoPauseRule
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.global.hash.stableHash
import foundry.support.Contracts
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addChannel
import foundry.support.concurrently
import foundry.support.count
import foundry.support.randomKey
import foundry.support.whileFailing
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P3-49. 오류가 이어지거나 결과 불명이 쌓인 채널만 한 번 정지하고, 재개하면 그 뒤에 생긴 것만 센다. */
@WorkflowTest
class AutoPausePostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val autoPause: AutoPause,
    private val admin: ProductionPauseAdmin,
    private val pauses: ProductionPauseStore,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val recovery: JobRecovery,
    private val transactions: TransactionTemplate,
) {
    private val jdbc get() = workflow.jdbc
    private val scope get() = ProductionPause.Channel(workflow.channel)

    @BeforeEach
    fun reset() = workflow.reset()

    /** worker 들이 같은 때에 실패를 적고, orchestrator 여럿이 함께 정지한다. */
    @Test
    fun `the same error in a row pauses only that channel and records it once`() {
        val other = jdbc.addChannel()
        // 다른 채널의 실패 둘과 성공 하나. 채널을 가르지 않고 세면 이 채널이 한 번만 실패해도 정지하거나, 끝까지 정지하지 않는다
        listOf("SEARCH_FAILED", "SEARCH_FAILED", null).forEach { endElsewhere(other, it) }
        val running = List(3) { accept(workflow.startRun()) }
        assertTrue(completion.fail(running[0], PermanentJobException("SEARCH_FAILED")) == JobStatus.FAILED)
        assertNull(cause())
        assertNull(autoPause.pause(workflow.channel))
        concurrently(2) { completion.fail(running[it + 1], PermanentJobException("SEARCH_FAILED")) }

        val expected = AutoPauseCause(workflow.channel, AutoPauseReason.REPEATED_ERROR, 3, "DISCOVERY_RUN", "SEARCH_FAILED")
        assertEquals(expected, cause())
        assertEquals(listOf(expected), concurrently(4) { autoPause.pause(workflow.channel) }.filterNotNull())
        assertEquals(
            listOf(
                mapOf(
                    "scope" to "CHANNEL", "reason" to "REPEATED_ERROR", "revision" to "1", "jobs" to "3",
                    "jobType" to "DISCOVERY_RUN", "errorCode" to "SEARCH_FAILED",
                ),
            ),
            autoPaused(),
        )
        assertTrue(scope in pauses.active())
        assertNull(cause())
        assertThrows(JobStateConflictException::class.java) { workflow.startRun() }
        assertTrue(ProductionPause.Channel(other) !in pauses.active())
        assertNull(autoPause.pause(other))
    }

    /** lease 회수는 실패를 적는 worker 를 거치지 않는다. */
    @ParameterizedTest
    @EnumSource(names = ["NARRATION_LINE", "TOPIC_RESEARCH"])
    fun `unresolved results pile up into a pause`(type: JobType) {
        val external = List(3) { workflow.startRun() }.onEach {
            accept(it)
            workflow.change(it, become(type))
        }
        external.take(2).forEach(workflow::expireLease)
        recovery.reclaimExpired()
        assertNull(cause())
        workflow.expireLease(external[2])
        recovery.reclaimExpired()
        assertEquals(AutoPauseCause(workflow.channel, AutoPauseReason.UNRESOLVED_RESULTS, 3), cause())
        assertNotNull(autoPause.pause(workflow.channel))
        assertEquals(listOf(mapOf("scope" to "CHANNEL", "reason" to "UNRESOLVED_RESULTS", "revision" to "1", "jobs" to "3")), autoPaused())
    }

    /** 끝난 순서대로다. `성공` 을 뺀 값은 오류 코드이고(`모름` 은 코드가 없음), 앞의 `?` 는 결과 불명, `음성/` 과 `조사/` 는 다른 종류, `옛/` 은 오래전 접수, `대기/` 는 다시 시도할 작업이다. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "A A", "A A 성공 A", "A A B", "A B A", "음성/A A A", "옛/A A A", "?A ?A", "?A ?A A A",
            "PRODUCTION_PAUSED PRODUCTION_PAUSED PRODUCTION_PAUSED", "APPROVAL_STALE APPROVAL_STALE APPROVAL_STALE",
            "?CANCEL_REQUESTED ?CANCEL_REQUESTED ?CANCEL_REQUESTED", "A 성공 ?A ?A A", "A A 모름", "A A 대기/A", "조사/A A 조사/A",
            "BUDGET_EXHAUSTED BUDGET_EXHAUSTED BUDGET_EXHAUSTED", "TEXT_LIMIT_REACHED TEXT_LIMIT_REACHED TEXT_LIMIT_REACHED",
            "TEXT_NOT_OWNER TEXT_NOT_OWNER TEXT_NOT_OWNER",
        ],
    )
    fun `fewer or interrupted failures do not pause`(ends: String) {
        ends.split(" ").forEach(::end)
        assertNull(cause())
        assertNull(autoPause.pause(workflow.channel))
    }

    /** 사람이 한 일의 결과와 다른 종류의 성공은 이어진 오류를 끊지 않는다. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "B 성공 A A A", "A PRODUCTION_SUPERSEDED A A", "A 음성/성공 A A", "A ?A A A", "옛/성공 A A A", "음성/A 음성/A A 음성/A", "조사/A 성공 조사/A 조사/A",
        ],
    )
    fun `failures are in a row when nothing of the same kind succeeds between them`(ends: String) {
        ends.split(" ").forEach(::end)
        assertEquals(AutoPauseReason.REPEATED_ERROR to "A", cause()?.let { it.reason to it.errorCode })
    }

    /** 결과를 모르는 요청이 남아 있으면 그것부터 알린다. */
    @Test
    fun `unresolved results come before a repeated error`() {
        "A A A ?B ?C ?D ?D".split(" ").forEach(::end)
        assertEquals(AutoPauseCause(workflow.channel, AutoPauseReason.UNRESOLVED_RESULTS, 4), cause())
    }

    @Test
    fun `what a person or a limit stopped is not a fault`() {
        val research = listOf("ANSWER_STOPPED", "CONVERSATION_ARCHIVED", "CONVERSATION_BUSY", "REQUESTER_NOT_ALLOWED")
        val expected = ProductionStop.entries.map { it.name } + BudgetRefusal.entries.map { "BUDGET_$it" } +
            research.map { "RESEARCH_$it" } + "TEXT_LIMIT_REACHED" + (AccessRefusal.entries - AccessRefusal.TRY_LATER).map { "TEXT_$it" }
        assertEquals(emptySet<String>(), expected.toSet() - AutoPauseRule.IGNORED_ERRORS)
        val refusedByProvider = setOf("TEXT_NOT_ELIGIBLE", "TEXT_REJECTED", "TEXT_PROVIDER_ERROR")
        assertEquals(emptySet<String>(), refusedByProvider intersect AutoPauseRule.IGNORED_ERRORS)
    }

    /** 채널을 재개해도, 전체를 재개해도 그 전의 실패는 사람이 이미 본 것이다. */
    @ParameterizedTest
    @EnumSource(names = ["REPEATED_ERROR", "UNRESOLVED_RESULTS"])
    fun `only what happened after a resume counts`(reason: AutoPauseReason) {
        val failure = if (reason == AutoPauseReason.REPEATED_ERROR) "A" else "?A"
        val running = workflow.startRun()
        repeat(3) { end(failure) }
        assertNotNull(autoPause.pause(workflow.channel))
        end(failure, running)
        resume(scope)
        assertNull(cause())
        assertNull(autoPause.pause(workflow.channel))

        repeat(2) { end(failure) }
        assertNull(cause())
        try {
            set(ProductionPause.Global, paused = true)
        } finally {
            resume(ProductionPause.Global)
        }
        repeat(2) { end(failure) }
        assertNull(cause())

        end(failure)
        assertEquals(reason, autoPause.pause(workflow.channel)?.reason)
        assertEquals(listOf("1", "3"), autoPaused().map { it["revision"] })
    }

    /** 스캔이 찾은 뒤 다른 프로세스가 정지하고 사람이 재개했다. 찾은 근거로 다시 정지하면 재개가 되돌아간다. */
    @Test
    fun `a resume while waiting for the lock wins over the old cause`() {
        repeat(3) { end("A") }
        assertNotNull(cause())
        val waiting = transactions.execute {
            set(scope, paused = true)
            CompletableFuture.supplyAsync { autoPause.pause(workflow.channel) }.also { awaitWaiter(); resume(scope) }
        }!!
        assertNull(waiting.get(10, TimeUnit.SECONDS))
        assertTrue(scope !in pauses.active())
        assertEquals(emptyList<Any>(), autoPaused())
    }

    /** 시작한 접수가 끝난 뒤에 정지한다. 정지가 먼저 보이면 그 접수는 정지한 채널에 작업을 남긴다. */
    @Test
    fun `a pause waits for what has already started`() {
        repeat(3) { end("A") }
        val waiting = transactions.execute {
            pauses.lockStart(workflow.channel)
            CompletableFuture.supplyAsync { autoPause.pause(workflow.channel) }.also {
                awaitWaiter()
                assertTrue(scope !in pauses.active())
            }
        }!!
        assertNotNull(waiting.get(10, TimeUnit.SECONDS))
    }

    @Test
    fun `a pause that cannot be recorded does not happen`() {
        repeat(3) { end("A") }
        jdbc.whileFailing("INSERT", "audit_log", "NEW.channel_id = '${workflow.channel}'") {
            assertThrows(DataAccessException::class.java) { autoPause.pause(workflow.channel) }
        }
        assertTrue(scope !in pauses.active())
        assertNotNull(autoPause.pause(workflow.channel))
    }

    /** 정지와 재개 어느 쪽도 끝난 작업을 바꾸거나 명령을 새로 내지 않고, 명령이 다시 와도 실행하지 않는다. */
    @Test
    fun `finished jobs are not run again after a resume`() {
        val done = accept(workflow.startRun()).also { completion.succeed(it) }
        repeat(3) { completion.fail(accept(workflow.startRun()), PermanentJobException("SEARCH_FAILED")) }
        end("?A")
        fun finished() = jdbc.sql(
            "SELECT id, to_jsonb(j)::text, (SELECT count(*) FROM outbox_events o WHERE o.job_id = j.id) FROM jobs j WHERE channel_id = ? ORDER BY id",
        ).param(workflow.channel).query().listOfRows()
        val before = finished()
        assertEquals(5, before.size)
        val waiting = accept(workflow.startRun()).id

        assertNotNull(autoPause.pause(workflow.channel))
        resume(scope)
        listOf(recovery.releaseDueRetries(), recovery.reclaimExpired(), recovery.releaseWaiting()).forEach { assertTrue(it.isEmpty()) }
        assertEquals(before, finished().filterNot { it["id"] == waiting })

        val command = jdbc.sql("SELECT event_id FROM outbox_events WHERE job_id = ? AND event_type = ?")
            .params(done.id, done.type.requestedEvent).query(UUID::class.java).single()
        val again = JobCommand(
            command, done.traceId, done.channelId, 0, done.id, done.generation, done.type,
        )
        assertEquals(AcceptResult.Duplicate, acceptance.accept(again))
        assertTrue(acceptance.accept(again.copy(eventId = UUID.randomUUID())) is AcceptResult.Ignored)
        assertEquals(before, finished().filterNot { it["id"] == waiting })
    }

    /**
     * 5초마다 읽는다. 오래된 작업이 쌓여도 그 수만큼 읽지 않게, 채널과 접수 시각이 모두 인덱스의 범위 조건이어야 한다.
     * 모든 채널을 읽는 계획은 채널 수와 남아 있던 통계에 따라 바뀐다. 조건이 같은 채널 하나의 조회는 늘 한 채널로 추정해 바뀌지 않는다.
     */
    @Test
    fun `the scan reads only recent jobs through the index of the channel`() {
        val plan = transactions.execute { status ->
            jdbc.sql(
                """
                INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, input, status,
                                  trace_id, created_at)
                SELECT gen_random_uuid(), :channel, 'CHANNEL', :channel, 0, 'DISCOVERY_RUN', md5(n::text) || md5(n::text), '{}',
                       'SUCCEEDED', 'trace', now() - n * INTERVAL '1 hour'
                FROM generate_series(1, 20000) n
                """,
            ).param("channel", workflow.channel).update()
            jdbc.sql("ANALYZE jobs").update()
            val bound = autoPauseSql(byChannel = true).replace(":channelId", "'${workflow.channel}'")
                .replace(":windowSeconds", "${AutoPauseRule.WINDOW.toSeconds()}").replace(":ignoredErrors", "'A,B'")
                .replace(":unresolvedResults", "3").replace(":repeatedErrors", "3")
            jdbc.sql("EXPLAIN $bound").query { rs, _ -> rs.getString(1) }.list().also { status.setRollbackOnly() }
        }!!
        val scan = plan.indexOfFirst { "jobs_channel_created_idx" in it }
        val range = plan.drop(scan + 1).firstOrNull().orEmpty()
        assertTrue(scan >= 0 && "Index Cond" in range && "channel_id =" in range && "created_at >" in range, plan.joinToString("\n"))
    }

    private fun cause() = autoPause.findCauses().singleOrNull { it.channelId == workflow.channel }

    private fun accept(job: Job) = (acceptance.accept(workflow.command(job)) as AcceptResult.Accepted).job

    /** 작업 하나를 끝낸다. 표기는 위의 시험에 있다. 정지 중에는 접수할 수 없어 앞에 접수한 [job] 을 준다. */
    private fun end(how: String, job: Job = workflow.startRun()) {
        val code = how.substringAfter('/').removePrefix("?")
        val status = when {
            code == "성공" -> JobStatus.SUCCEEDED
            how.startsWith("대기/") -> JobStatus.RETRY_WAIT
            "?" in how -> JobStatus.NEEDS_RECONCILIATION
            else -> JobStatus.FAILED
        }
        val sets = listOfNotNull(
            "status = '$status'", "updated_at = clock_timestamp()",
            "last_error_code = '$code'".takeIf { status != JobStatus.SUCCEEDED && code != "모름" },
            become(JobType.NARRATION_LINE).takeIf { how.startsWith("음성/") },
            if (how.startsWith("조사/")) become(JobType.TOPIC_RESEARCH) else null,
            "created_at = now() - INTERVAL '8 days'".takeIf { how.startsWith("옛/") },
        )
        assertEquals(1, workflow.change(job, sets.joinToString()))
    }

    /** 작업의 종류를 바꾼다. 조사는 대상이 주제이고 주제마다 끝나지 않은 작업이 하나라 주제도 새로 만든다. */
    private fun become(type: JobType): String {
        if (type != JobType.TOPIC_RESEARCH) return "type = '$type'"
        val topic = UUID.randomUUID()
        jdbc.sql("INSERT INTO topics (id, channel_id, title, status) VALUES (?, ?, '통신', 'RESEARCHING')")
            .params(topic, workflow.channel).update()
        return "type = '$type', subject_type = 'TOPIC', subject_id = '$topic', topic_id = '$topic'"
    }

    /** 접수하는 사용자는 채널 하나에만 속한다. 다른 채널에는 끝난 작업만 넣는다. */
    private fun endElsewhere(channel: UUID, errorCode: String?) = jdbc.sql(
        """
        INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, input, status,
                          last_error_code, trace_id, updated_at)
        VALUES (gen_random_uuid(), :channel, 'CHANNEL', :channel, 0, 'DISCOVERY_RUN', :hash, '{}', :status, :code, 'trace', clock_timestamp())
        """,
    ).param("channel", channel).param("hash", stableHash(UUID.randomUUID().toString()))
        .param("status", if (errorCode == null) "SUCCEEDED" else "FAILED").param("code", errorCode).update()

    private fun resume(scope: ProductionPause) = set(scope, paused = false)

    /** 관리자가 화면에서 하는 것과 같은 경로다. 감사 기록까지 남는다. */
    private fun set(scope: ProductionPause, paused: Boolean) = admin.change(
        Actor(workflow.actor.userId, workflow.actor.loginId, admin = true), scope, paused,
        if (paused) PauseReason.INCIDENT else PauseReason.RESOLVED, randomKey(), "trace",
    )

    /** 이 채널을 시스템이 정지한 기록. */
    private fun autoPaused(): List<Map<String, String>> = jdbc.sql(
        """
        SELECT a.safe_details::text FROM audit_log a
        WHERE a.channel_id = ? AND a.action = 'PRODUCTION_PAUSED' AND a.entity_type = 'PRODUCTION_PAUSE' AND a.actor_id IS NULL
        ORDER BY a.created_at
        """,
    ).param(workflow.channel).query(String::class.java).list().map { row ->
        Contracts.json.readTree(row).properties().associate { (name, value) -> name to value.asString() }
    }

    private fun awaitWaiter() = await().pollInSameThread().atMost(Duration.ofSeconds(8)).until {
        jdbc.count("pg_locks WHERE locktype = 'advisory' AND NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))") > 0
    }
}
