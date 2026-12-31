package foundry.domainlayer.job.adapter.out.metrics

import foundry.domainlayer.job.adapter.out.persistence.JdbcWorkflowStats
import foundry.domainlayer.job.adapter.out.persistence.PENDING_EVENTS_SQL
import foundry.domainlayer.job.adapter.out.persistence.WorkflowStats
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.global.metrics.MetricsSettings
import foundry.global.metrics.StateProbe
import foundry.support.MovableClock
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.eventually
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** P5-05. DB 에서 읽은 작업과 outbox 의 상태. 읽지 못한 것이 밀린 작업이 없는 것으로 보이면 안 된다. */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class WorkflowStatsPostgresTest @Autowired constructor(private val workflow: Workflow, private val stats: JdbcWorkflowStats) {
    private val settings = MetricsSettings(0, "127.0.0.1", listOf("localhost"), Duration.ofSeconds(15))
    private val clock = MovableClock()

    @BeforeEach
    fun reset() = workflow.reset()

    private inner class Sampler(read: () -> WorkflowStats = stats::read) {
        val registry = SimpleMeterRegistry()
        val gauges = WorkflowStateGauges(settings, registry, read, clock)

        /** `job_type` 과 `status` 를 뺀 라벨은 없다. */
        fun values(): Map<String, Double> = registry.meters.filterIsInstance<Gauge>()
            .associate { gauge -> gauge.id.tags.joinToString(" ", "${gauge.id.name} ") { it.value }.trim() to gauge.value() }

        fun failures() = registry.get("foundry.state.sample.failures").counter().count()
    }

    @Test
    fun `open jobs are counted by state with the age of the oldest`() {
        listOf(100, 150).forEach { change(workflow.startRun(), "READY", since(it)) }
        // 수락한 뒤 heartbeat 는 updated_at 을 바꾸지 않는다
        run(leaseUntil = "now() + INTERVAL '1 minute'", acceptedAgo = 400)
        run(leaseUntil = "now() - INTERVAL '1 second'", acceptedAgo = 30)
        change(workflow.startRun(), "RETRY_WAIT", "updated_at = now() - INTERVAL '900 seconds', next_run_at = now() + INTERVAL '1 hour'")
        change(workflow.startRun(), "NEEDS_RECONCILIATION", "type = 'FUTURE_RUN'")
        change(workflow.startRun(), "BLOCKED", "type = 'OTHER_FUTURE_RUN'")
        listOf("SUCCEEDED", "FAILED", "CANCELLED").forEach { change(workflow.startRun(), it, "updated_at = now() - INTERVAL '1 day'") }

        val sampler = Sampler().apply { gauges.sample() }
        val counts = sampler.values().filter { (name, value) -> name.startsWith("foundry.jobs ") && value > 0 }
        assertEquals(
            mapOf(
                "foundry.jobs discovery_run ready" to 2.0, "foundry.jobs discovery_run running" to 2.0,
                "foundry.jobs discovery_run retry_wait" to 1.0, "foundry.jobs other needs_reconciliation" to 1.0,
                "foundry.jobs other blocked" to 1.0,
            ),
            counts,
        )
        assertAge(150, sampler, "foundry.jobs.oldest.age discovery_run ready")
        assertAge(400, sampler, "foundry.jobs.oldest.age discovery_run running")
        assertEquals(0.0, sampler.values()["foundry.jobs.oldest.age discovery_run retry_wait"], "아직 때가 아닌 재시도는 밀린 것이 아니다")
        assertEquals(1.0, sampler.values()["foundry.jobs.lease.expired discovery_run"])
        assertEquals(0.0, sampler.values()["foundry.jobs.lease.expired other"])
    }

    @Test
    fun `only events that are due are pending`() {
        assertEquals(listOf(0L, 0.0), stats.read().let { listOf(it.pendingEvents, it.oldestPendingSeconds) })
        val events = List(4) { workflow.addEvent("workflow.events.v1") }
        listOf(
            "available_at = now() - INTERVAL '70 seconds'",
            "available_at = now() - INTERVAL '10 seconds'",
            "available_at = now() + INTERVAL '1 hour'",
            "available_at = now() - INTERVAL '1 day', status = 'SENT', sent_at = now()",
        ).zip(events).forEach { (change, id) ->
            workflow.jdbc.sql("UPDATE outbox_events SET $change WHERE event_id = ?").param(id).update()
        }
        val sampler = Sampler().apply { gauges.sample() }
        assertEquals(2.0, sampler.values()["foundry.outbox.pending"])
        assertAge(70, sampler, "foundry.outbox.oldest.pending.age")
    }

    /** PostgreSQL의 CURRENT_TIMESTAMP는 한 트랜잭션 안에서 고정된다. */
    @Test
    fun `outbox delay follows the oldest pending event and clears after the last send`(
        @Autowired transactions: TransactionTemplate,
        @Autowired outbox: OutboxStore,
    ) = transactions.executeWithoutResult {
        fun pending(secondsAgo: Int): UUID {
            val id = workflow.addEvent("workflow.events.v1")
            workflow.jdbc.sql(
                "UPDATE outbox_events SET available_at = CURRENT_TIMESTAMP - ? * INTERVAL '1 second' WHERE event_id = ?",
            ).params(secondsAgo, id).update()
            return id
        }

        val sampler = Sampler()
        fun assertPending(count: Int, seconds: Int) {
            sampler.gauges.sample()
            val values = sampler.values()
            assertEquals(count.toDouble(), values["foundry.outbox.pending"])
            assertEquals(seconds.toDouble(), values["foundry.outbox.oldest.pending.age"])
        }

        val newer = pending(15)
        val oldest = pending(90)
        assertPending(2, 90)

        val token = UUID.randomUUID()
        outbox.claimDue(token, 2, Duration.ofMinutes(1))
        assertEquals(1, outbox.markSent(token, listOf(oldest)))
        assertPending(1, 15)

        assertEquals(1, outbox.markSent(token, listOf(newer)))
        assertPending(0, 0)
    }

    /** 보낸 행이 쌓여도 표본이 느려지지 않는다. */
    @Test
    fun `pending events are read through the partial index`() {
        val pending = workflow.addEvent("workflow.events.v1")
        workflow.jdbc.sql(
            """
            INSERT INTO outbox_events (event_id, channel_id, topic_suffix, partition_key, event_type, envelope, status, sent_at)
            SELECT id, channel_id, topic_suffix, partition_key, event_type,
                jsonb_set(envelope, '{eventId}', to_jsonb(id::text)), 'SENT', CURRENT_TIMESTAMP
            FROM outbox_events, LATERAL (SELECT gen_random_uuid() AS id FROM generate_series(1, 5000)) sent
            WHERE event_id = ?
            """,
        ).param(pending).update()
        workflow.jdbc.sql("ANALYZE outbox_events").update()
        val plan = workflow.jdbc.sql("EXPLAIN $PENDING_EVENTS_SQL").query(String::class.java).list().joinToString("\n")
        assertTrue("outbox_events_pending_idx" in plan, plan)
    }

    @Test
    fun `a failed sample shows nothing instead of zero`(output: CapturedOutput) {
        workflow.startRun()
        val sampler = Sampler()
        assertTrue(sampler.states().all { it.isNaN() }, "읽기 전")
        assertEquals(0.0, sampler.values()["foundry.state.sample.timestamp"])
        sampler.gauges.sample()
        assertTrue(sampler.states().none { it.isNaN() })
        val sampledAt = clock.now.epochSecond.toDouble()
        assertEquals(sampledAt, sampler.values()["foundry.state.sample.timestamp"])

        clock.advance(Duration.ofSeconds(15))
        workflow.jdbc.sql("ALTER TABLE outbox_events RENAME TO outbox_events_gone").update()
        try {
            sampler.gauges.sample()
        } finally {
            workflow.jdbc.sql("ALTER TABLE outbox_events_gone RENAME TO outbox_events").update()
        }
        assertTrue(sampler.states().all { it.isNaN() }, sampler.values().toString())
        assertEquals(1.0, sampler.failures())
        assertEquals(sampledAt, sampler.values()["foundry.state.sample.timestamp"], "마지막으로 읽은 때에 멈춘다")
        assertTrue("작업 상태를 읽지 못했습니다" in output.all)

        sampler.gauges.sample()
        assertEquals(1.0, sampler.values()["foundry.jobs discovery_run ready"], "다음 주기에 돌아온다")
    }

    /** 읽는 스레드가 DB 에서 멈추면 실패도 없이 옛 값이 남는다. */
    @Test
    fun `an old sample is not shown as the current state`() {
        val sampler = Sampler().apply { gauges.sample() }
        clock.advance(Duration.ofSeconds(45))
        assertTrue(sampler.states().none { it.isNaN() })
        clock.advance(Duration.ofSeconds(1))
        assertTrue(sampler.states().all { it.isNaN() })
    }

    /** 경고는 max 로 묶는다. 값이 다르면 하나가 다른 하나를 가린다. */
    @Test
    fun `two orchestrators report the same state`() {
        workflow.startRun()
        run(leaseUntil = "now() - INTERVAL '1 second'", acceptedAgo = 30)
        val (first, second) = List(2) { Sampler().apply { gauges.sample() }.values().filterKeys { "age" !in it } }
        assertEquals(first, second)
        assertEquals(1.0, first["foundry.jobs discovery_run ready"])
    }

    @Test
    fun `a failure does not end the sampling`() {
        val reads = AtomicInteger()
        val extra = AtomicInteger()
        val fast = MetricsSettings(0, "127.0.0.1", listOf("localhost"), Duration.ofSeconds(1))
        val gauges = WorkflowStateGauges(
            fast, SimpleMeterRegistry(), { if (reads.getAndIncrement() == 0) error("down") else stats.read() },
            probes = listOf(StateProbe { if (extra.getAndIncrement() == 0) error("probe down") }),
        )
        gauges.start()
        try {
            eventually { reads.get() >= 2 && extra.get() >= 2 }
            assertTrue(gauges.isRunning)
        } finally {
            gauges.stop()
        }
        assertFalse(gauges.isRunning)
    }

    /** 표본 자체의 값을 뺀 gauge. */
    private fun Sampler.states() = values().filterKeys { !it.startsWith("foundry.state") }.values

    private fun assertAge(seconds: Int, sampler: Sampler, name: String) {
        val age = sampler.values().getValue(name)
        assertTrue(age >= seconds && age < seconds + 25, "$name $age")
    }

    private fun change(job: Job, status: String, set: String) {
        workflow.jdbc.sql("UPDATE jobs SET status = ?, $set WHERE id = ?").params(JobStatus.valueOf(status).name, job.id).update()
    }

    /** 접수할 때 두 시각은 같다. */
    private fun since(seconds: Int) = "(updated_at, next_run_at) = (now() - INTERVAL '$seconds seconds', now() - INTERVAL '$seconds seconds')"

    private fun run(leaseUntil: String, acceptedAgo: Int) = change(
        workflow.startRun(), "RUNNING",
        "${since(acceptedAgo)}, lease_until = $leaseUntil, lease_token = gen_random_uuid(), worker_id = 'test'",
    )
}
