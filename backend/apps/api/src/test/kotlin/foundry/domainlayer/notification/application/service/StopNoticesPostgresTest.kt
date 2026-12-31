package foundry.domainlayer.notification.application.service

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.job.application.service.AutoPause
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.domainlayer.job.application.service.PauseReason
import foundry.domainlayer.job.application.service.ProductionPauseAdmin
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.notification.application.port.out.NotificationStore
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.application.port.out.StoppedContent
import foundry.support.KafkaEnv
import foundry.support.ReviewedProduction
import foundry.support.ReviewedScript
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.concurrently
import foundry.support.count
import foundry.support.eventually
import foundry.support.randomKey
import foundry.support.startRole
import foundry.support.subscribe
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/**
 * P3-61. 멈춘 제작은 콘텐츠마다 묶어 한 건, 스스로 한 정지는 한 건이고, 사람이 한 일은 알리지 않는다.
 *
 * 스캔은 DB 전체를 보고 다른 시험이 정지한 채널도 알리므로 자기 채널의 알림만 센다. 기다리는 대신 [pass] 로 있던 행을 옛것으로 만든다.
 */
@WorkflowTest
class StopNoticesPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val beans: BeanFactory,
    private val store: NotificationStore,
    private val intake: NotificationIntake,
    private val push: PushStore,
    private val acceptance: JobAcceptance,
    private val recovery: JobRecovery,
    private val autoPause: AutoPause,
    private val admin: ProductionPauseAdmin,
    private val transactions: TransactionTemplate,
) {
    private val jdbc get() = workflow.jdbc
    private val notices = StopNotices(store, intake, transactions)

    @BeforeEach
    fun reset() = workflow.reset()

    @Test
    fun `sixty stopped jobs of a content make one notification after a quiet minute`() {
        val device = push.subscribe(jdbc.addUser(BcryptPasswordHasher()).also { jdbc.addMember(workflow.channel, it, "VIEWER") })
        val content = approve()
        content.stop(count = 60)
        pass(50)
        assertEquals(0, scan())
        pass(11)
        assertEquals(1, scan())
        val row = jdbc.sql(
            """
            SELECT n.subject_id, d.subscription_id, n.occurred_at = (SELECT max(updated_at) FROM jobs) AS last_stop,
                   d.expires_at = n.occurred_at + INTERVAL '24 hours' AS one_day
            FROM notifications n JOIN push_deliveries d ON d.notification_id = n.id WHERE n.channel_id = ?
            """,
        ).param(workflow.channel).query().singleRow()
        assertEquals(mapOf("subject_id" to content.id, "subscription_id" to device, "last_stop" to true, "one_day" to true), row)

        assertEquals(1, scan())
        pass(3600)
        assertEquals(1, scan())
        content.stop()
        assertEquals(1, scan())
        pass(61)
        assertEquals(2, scan())
        assertEquals(2, scan())
    }

    @Test
    fun `jobs that keep stopping are told after five minutes`() {
        val content = approve()
        content.stop()
        repeat(5) {
            pass(50)
            content.stop()
            assertEquals(0, scan())
        }
        pass(51)
        assertEquals(1, scan())
    }

    /** 둘 다 앞 알림이 없는 것을 읽은 뒤에 적는다. */
    @Test
    fun `scans that found the same stop make one notification`() {
        approve().stop()
        pass(61)
        val found = CyclicBarrier(2)
        val racing = object : NotificationStore by store {
            override fun findStoppedContents(
                acceptedWithin: Duration, stoppedWithin: Duration, ignoredErrors: Set<String>, quiet: Duration, maxWait: Duration,
            ): List<StoppedContent> = store.findStoppedContents(acceptedWithin, stoppedWithin, ignoredErrors, quiet, maxWait)
                .also { found.await(10, TimeUnit.SECONDS) }
        }
        concurrently(2) { StopNotices(racing, intake, transactions).scan() }
        assertEquals(1, told())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "FAILED PRODUCTION_PAUSED", "FAILED APPROVAL_STALE", "FAILED PRODUCTION_SUPERSEDED", "FAILED NARRATION_PLAN_OUTDATED",
            "NEEDS_RECONCILIATION CANCEL_REQUESTED", "BLOCKED SPEECH_FAILED", "CANCELLED SPEECH_FAILED", "RETRY_WAIT SPEECH_FAILED",
        ],
    )
    fun `what a person did and what is not over are not told`(end: String) {
        approve().stop(end)
        pass(61)
        assertEquals(0, scan())
    }

    @ParameterizedTest
    @ValueSource(strings = ["FAILED BUDGET_EXHAUSTED", "FAILED", "NEEDS_RECONCILIATION PROVIDER_OUTCOME_UNKNOWN"])
    fun `a stop that waits for a person is told`(end: String) {
        approve().stop(end)
        pass(61)
        assertEquals(1, scan())
    }

    /** lease 회수는 실패를 적는 worker 를 거치지 않는다. */
    @Test
    fun `a job reclaimed after its worker died is told`() {
        val script = ReviewedScript(beans, workflow.actor, workflow.channel)
        val revision = script.edit()
        val job = script.start(revision, script.decide(revision), type = JobType.NARRATION_LINE)
        acceptance.accept(workflow.command(job))
        assertEquals(1, workflow.expireLease(job))
        recovery.reclaimExpired()
        assertEquals("NEEDS_RECONCILIATION", workflow.status(job))
        pass(61)
        assertEquals(1, scan())
    }

    @Test
    fun `only recent stops of a content count`() {
        jdbc.sql(
            """
            INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, status, trace_id,
                              created_at, updated_at)
            VALUES (gen_random_uuid(), :channel, 'CHANNEL', :channel, 0, 'DISCOVERY_RUN', :hash, 'FAILED', 'trace',
                    now() - INTERVAL '1 hour', now() - INTERVAL '2 minutes')
            """,
        ).param("channel", workflow.channel).param("hash", "a".repeat(64)).update()
        assertEquals(0, scan())

        val old = approve()
        old.stop(stoppedAgo = "24 hours 1 minute", acceptedAgo = "2 days")
        old.stop(stoppedAgo = "2 minutes", acceptedAgo = "7 days 1 minute")
        assertEquals(0, scan())
        approve().stop(stoppedAgo = "23 hours 59 minutes", acceptedAgo = "6 days 23 hours")
        assertEquals(1, scan())
    }

    /** 새 접수는 대본을 고친 뒤의 것이어도 앞의 멈춤을 이미 본 것이다. */
    @Test
    fun `a job accepted after the stop ends the wait for a person`() {
        val content = approve()
        content.stop()
        pass(61)
        val edited = content.script.edit()
        content.script.start(edited, content.script.decide(edited), type = JobType.NARRATION_LINE)
        assertEquals(0, scan())
        // 다른 콘텐츠의 접수는 상관없다
        approve().stop(stoppedAgo = "2 minutes")
        assertEquals(1, scan())
        // 새로 접수한 것이 멈추면 그것은 알린다
        jdbc.sql("UPDATE jobs SET status = 'FAILED', updated_at = clock_timestamp() WHERE revision_id = ?").param(edited.id).update()
        pass(61)
        assertEquals(2, scan())
    }

    /** 완성본을 적은 뒤에 worker 가 죽기를 되풀이했다. 만든 것은 만든 것이다. */
    @Test
    fun `a render that saved its video is not told`() {
        val reviewed = ReviewedProduction(beans, workflow.actor, workflow.channel)
        val production = reviewed.start()
        val content = with(reviewed) { Approved(script, revision.id, scriptApproval) }
        val input = """{"productionId":"${production.id}"}"""
        val job = content.stop("FAILED LEASE_EXPIRED", type = JobType.RENDER_FINAL, input = input).single()
        val asset = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                                rights_status, status, ready_at, expires_at)
            VALUES (:id, :channel, 'VIDEO', 'video/mp4', 'channels/' || :channel || '/assets/' || :id || '/original.mp4',
                    :hash, 1, 5000, 'LOCAL', 'REVIEW_REQUIRED', 'READY', now(), now() + INTERVAL '1 day')
            """,
        ).param("id", asset).param("channel", workflow.channel).param("hash", "a".repeat(64)).update()
        jdbc.sql(
            """
            INSERT INTO renders (id, channel_id, production_id, job_id, asset_id, timeline_sha256, check_record)
            VALUES (gen_random_uuid(), ?, ?, ?, ?, ?, '{}')
            """,
        ).params(workflow.channel, production.id, job, asset, "b".repeat(64)).update()
        pass(61)
        assertEquals(0, scan())
        content.stop("FAILED RENDER_FAILED", type = JobType.RENDER_FINAL, input = input)
        pass(61)
        assertEquals(1, scan())
    }

    @Test
    fun `a pause by the system is told once each time and a pause by a person is not`() {
        fun tellAfterFailures() {
            stopChannelJobs()
            assertNotNull(autoPause.pause(workflow.channel))
            repeat(2) { scan() }
        }
        change(paused = true)
        assertEquals(0, scan())
        change(paused = false)
        tellAfterFailures()
        val row = jdbc.sql("SELECT kind, subject_type, subject_id FROM notifications WHERE channel_id = ?").param(workflow.channel)
            .query().singleRow()
        assertEquals(mapOf("kind" to "PRODUCTION_STOPPED", "subject_type" to "NONE", "subject_id" to null), row)

        change(paused = false)
        assertEquals(1, scan())
        change(paused = true)
        assertEquals(1, scan())
        change(paused = false)
        tellAfterFailures()
        assertEquals(2, told())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a pause older than a day is not told`(old: Boolean) {
        val state = UUID.randomUUID()
        jdbc.sql("INSERT INTO production_pause_state (id, scope, channel_id, paused, revision) VALUES (?, 'CHANNEL', ?, true, 1)")
            .params(state, workflow.channel).update()
        jdbc.sql(
            """
            INSERT INTO audit_log (id, channel_id, action, entity_type, entity_id, trace_id, safe_details, created_at)
            VALUES (gen_random_uuid(), ?, 'PRODUCTION_PAUSED', 'PRODUCTION_PAUSE', ?, 'trace', '{"revision":"1"}',
                    now() - CAST(? AS interval))
            """,
        ).params(workflow.channel, state, if (old) "24 hours 1 minute" else "23 hours 59 minutes").update()
        assertEquals(if (old) 0 else 1, scan())
    }

    /** 보관을 풀면 다시 볼 일이 된다. */
    @ParameterizedTest
    @ValueSource(strings = ["channels", "contents"])
    fun `what a person archived is not told`(table: String) {
        val content = approve()
        content.stop()
        pass(61)
        fun archive(at: String) = jdbc.sql("UPDATE $table SET archived_at = $at WHERE id = ?")
            .param(if (table == "channels") workflow.channel else content.id).update()
        archive("now()")
        assertEquals(0, scan())
        archive("NULL")
        assertEquals(1, scan())
    }

    @Test
    fun `an archived channel is not told that it was paused`() {
        stopChannelJobs()
        assertNotNull(autoPause.pause(workflow.channel))
        jdbc.sql("UPDATE channels SET archived_at = now() WHERE id = ?").param(workflow.channel).update()
        assertEquals(0, scan())
    }

    @Test
    fun `a content that cannot be saved holds back nothing and is told by the next scan`() {
        val (broken, other) = List(2) { approve().also { it.stop() } }
        pass(61)
        fun told(content: Approved) = jdbc.count("notifications WHERE subject_id = ?", content.id)
        jdbc.whileFailing("INSERT", "notifications", "NEW.subject_id = '${broken.id}'") { scan() }
        assertEquals(listOf(0, 1), listOf(broken, other).map(::told))
        scan()
        assertEquals(listOf(1, 1), listOf(broken, other).map(::told))
    }

    @Test
    fun `a channel paused by the system is told even when contents cannot be read`() {
        val unreadable = object : NotificationStore by store {
            override fun findStoppedContents(
                acceptedWithin: Duration, stoppedWithin: Duration, ignoredErrors: Set<String>, quiet: Duration, maxWait: Duration,
            ): List<StoppedContent> = error("database is down")
        }
        stopChannelJobs()
        assertNotNull(autoPause.pause(workflow.channel))
        StopNotices(unreadable, intake, transactions).scan()
        assertEquals(1, told())
    }

    /** 앱이 만드는 스레드가 스캔을 부른다. 푸시를 켜지 않아도 알림함에는 쌓인다. */
    @Test
    fun `the orchestrator scans by itself`() {
        approve().stop()
        pass(61)
        startRole(KafkaEnv("workflow.notifications.v1", "workflow.events.v1"), "orchestrator").use { eventually { told() == 1 } }
    }

    /** 대본을 승인한 콘텐츠. */
    private inner class Approved(val script: ReviewedScript, private val revision: UUID, private val approval: UUID) {
        val id = script.content

        /** 접수한 지 [acceptedAgo] 된 작업 [count] 개가 [stoppedAgo] 전에 멈췄다. [end] 는 상태와 오류 코드이고 코드는 없을 수 있다. */
        fun stop(
            end: String = "FAILED SPEECH_FAILED", count: Int = 1, type: JobType = JobType.NARRATION_LINE, input: String = "{}",
            stoppedAgo: String = "0", acceptedAgo: String = "1 hour",
        ): List<UUID> = jdbc.sql(
            """
            INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, revision_id, script_approval_id, type,
                              parameter_hash, input, status, last_error_code, trace_id, created_at, updated_at)
            SELECT gen_random_uuid(), r.channel_id, 'REVISION', r.id, r.revision_no, r.id, :approval, :type,
                   md5(random()::text) || md5(n::text), CAST(:input AS jsonb), :status, :code, 'trace',
                   clock_timestamp() - CAST(:acceptedAgo AS interval), clock_timestamp() - CAST(:stoppedAgo AS interval)
            FROM content_revisions r, generate_series(1, :count) n WHERE r.id = :revision
            RETURNING id
            """,
        ).param("approval", approval).param("type", type.name).param("input", input)
            .param("status", end.substringBefore(' ')).param("code", end.substringAfter(' ', "").ifEmpty { null })
            .param("acceptedAgo", acceptedAgo).param("stoppedAgo", stoppedAgo).param("count", count).param("revision", revision)
            .query(UUID::class.java).list().filterNotNull()
    }

    private fun approve(): Approved {
        val script = ReviewedScript(beans, workflow.actor, workflow.channel)
        val revision = script.edit()
        return Approved(script, revision.id, script.decide(revision))
    }

    /** 이 채널에 있던 작업과 알림이 [seconds] 초 더 오래됐다. */
    private fun pass(seconds: Int) {
        jdbc.sql(
            """
            UPDATE jobs SET created_at = created_at - :seconds * INTERVAL '1 second', updated_at = updated_at - :seconds * INTERVAL '1 second'
            WHERE channel_id = :channel
            """,
        ).param("seconds", seconds).param("channel", workflow.channel).update()
        jdbc.sql("UPDATE notifications SET created_at = created_at - :seconds * INTERVAL '1 second' WHERE channel_id = :channel")
            .param("seconds", seconds).param("channel", workflow.channel).update()
    }

    /** 한 번 스캔한 뒤 이 채널의 알림 수. */
    private fun scan(): Int {
        notices.scan()
        return told()
    }

    private fun told() = jdbc.count("notifications WHERE kind = 'PRODUCTION_STOPPED' AND channel_id = ?", workflow.channel)

    /** 채널이 스스로 정지할 만큼 같은 오류로 실패한다. 채널의 작업이라 콘텐츠의 멈춤은 아니다. */
    private fun stopChannelJobs() = repeat(3) {
        workflow.change(workflow.startRun(), "status = 'FAILED', last_error_code = 'SEARCH_FAILED', updated_at = clock_timestamp()")
    }

    /** 관리자가 화면에서 하는 것과 같은 경로다. */
    private fun change(paused: Boolean) = admin.change(
        Actor(workflow.actor.userId, workflow.actor.loginId, admin = true), ProductionPause.Channel(workflow.channel), paused,
        if (paused) PauseReason.INCIDENT else PauseReason.RESOLVED, randomKey(), "trace",
    )
}
