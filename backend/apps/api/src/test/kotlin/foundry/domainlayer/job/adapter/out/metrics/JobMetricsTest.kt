package foundry.domainlayer.job.adapter.out.metrics

import foundry.domainlayer.job.application.port.out.ClaimedEvent
import foundry.domainlayer.job.application.port.out.EventPublisher
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.logging.withLogContext
import foundry.support.RecordingHandler
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 감싼 함수는 결과를 세기만 한다. 반환값과 예외는 감싸기 전과 같다. */
@ExtendWith(OutputCaptureExtension::class)
class JobMetricsTest {
    private val registry = SimpleMeterRegistry()
    private val metrics = JobMetrics(registry)
    private val job = AcceptedJob(
        UUID.randomUUID(), UUID.randomUUID(), JobType.DISCOVERY_RUN, generation = 1, attempt = 1, maxAttempts = 3,
        UUID.randomUUID(), "trace-1", emptyMap(), UUID.randomUUID(),
    )
    private val command = JobCommand(
        job.commandEventId, job.traceId, job.channelId, subjectVersion = 0, job.id, generation = 1, job.type,
    )

    @Test
    fun `the first event of every kind can be counted from zero`() {
        metrics.accepting { AcceptResult.Duplicate }
        metrics.running(RecordingHandler())
        metrics.heartbeating { true }
        metrics.completing { true }
        metrics.failing { _, _ -> null }
        metrics.retrying { emptyList() }
        metrics.reclaiming { emptyList() }
        metrics.deadLettering("discovery-v1") { _, _, _ -> }
        metrics.publishing { _, _ -> emptySet() }
        val types = JobType.entries.size
        assertEquals((4 + IgnoreReason.entries.size) * types, meters("foundry.job.commands").size)
        assertEquals(setOf("returned", "threw", "lease_lost"), meters("foundry.job.run").map { it.id.getTag("outcome") }.toSet())
        assertEquals(listOf(3 * types, 6 * types), listOf("foundry.job.heartbeats", "foundry.job.completions").map { meters(it).size })
        assertEquals(listOf(types, 3 * types), listOf("retries", "lease.reclaimed").map { meters("foundry.job.$it").size })
        assertEquals(4, meters("foundry.dead.letters").size)
        assertEquals(2, meters("foundry.outbox.published").size)
        assertEquals(types, meters("foundry.job.queue.wait").size)
        assertEquals(emptyMap<String, Double>(), counted())
    }

    @Test
    fun `accepted commands are counted with the time they waited`() {
        val accepted = AcceptResult.Accepted(job)
        assertSame(accepted, metrics.accepting { accepted }(command.copy(occurredAt = Instant.now().minusSeconds(90))))
        assertEquals(mapOf("accepted none" to 1.0), counted())
        val waited = registry.get("foundry.job.queue.wait").tag("job_type", "discovery_run").timer().totalTime(TimeUnit.SECONDS)
        assertTrue(waited in 90.0..120.0, "$waited")
    }

    /** 명령을 만든 프로세스의 시계가 앞서면 0 이고, 시각이 없거나 너무 멀면 재지 않는다. */
    @Test
    fun `a wrong time of occurrence never fails the command`() {
        val waits = { registry.get("foundry.job.queue.wait").tag("job_type", "discovery_run").timer() }
        val accept = metrics.accepting { AcceptResult.Accepted(job) }
        accept(command)
        assertEquals(0, waits().count())
        accept(command.copy(occurredAt = Instant.now().plusSeconds(3600)))
        assertEquals(1 to 0.0, waits().count().toInt() to waits().totalTime(TimeUnit.SECONDS))
        accept(command.copy(occurredAt = Instant.MIN))
        assertEquals(1, waits().count())
        assertEquals(mapOf("accepted none" to 3.0), counted())
    }

    @ParameterizedTest
    @EnumSource(IgnoreReason::class)
    fun `ignored commands are counted by reason`(reason: IgnoreReason) {
        val ignored = AcceptResult.Ignored(reason)
        assertSame(ignored, metrics.accepting { ignored }(command))
        assertSame(AcceptResult.Duplicate, metrics.accepting { AcceptResult.Duplicate }(command))
        assertEquals(mapOf("ignored ${reason.name.lowercase()}" to 1.0, "duplicate none" to 1.0), counted())
    }

    /** 실행하지 않았으므로 기다린 시간은 재지 않는다. */
    @Test
    fun `held commands are counted apart from ignored ones`() {
        assertSame(AcceptResult.Held, metrics.accepting { AcceptResult.Held }(command.copy(occurredAt = Instant.now())))
        assertEquals(mapOf("held none" to 1.0), counted())
        assertEquals(0, registry.get("foundry.job.queue.wait").tag("job_type", "discovery_run").timer().count())
    }

    /** 컨테이너의 재시도 로그에는 traceId 가 없어 여기서 남긴다. */
    @Test
    fun `a failed acceptance is counted, logged by kind and passed on`(output: CapturedOutput) {
        val failure = IllegalStateException("Failing row contains (PRIVATE)")
        val accept = metrics.accepting { throw failure }
        val thrown = assertThrows(IllegalStateException::class.java) { withLogContext("trace-1") { accept(command) } }
        assertSame(failure, thrown)
        assertEquals(mapOf("error none" to 1.0), counted())
        assertTrue("명령을 수락하지 못했습니다 cause=IllegalStateException" in output.all, output.all)
        assertFalse("PRIVATE" in output.all)
    }

    @Test
    fun `runs are timed by how they ended`() {
        val failure = IllegalStateException()
        metrics.running(RecordingHandler()).run(job, Lease())
        val throwing = metrics.running(RecordingHandler { _, _ -> throw failure })
        assertSame(failure, assertThrows(IllegalStateException::class.java) { throwing.run(job, Lease()) })
        // lease 를 잃으면 돌아왔든 던졌든 그 결과는 버린다
        val lost = Lease().apply { lost = true }
        assertThrows(IllegalStateException::class.java) { throwing.run(job, lost) }
        metrics.running(RecordingHandler()).run(job, lost)
        assertEquals(
            mapOf("returned" to 1L, "threw" to 1L, "lease_lost" to 2L),
            meters("foundry.job.run").associate { it.id.getTag("outcome") to (it as Timer).count() },
        )
    }

    @Test
    fun `heartbeats and completions keep their answer`() {
        val failure = IllegalStateException()
        listOf(metrics::heartbeating, metrics::completing).forEach { wrap ->
            assertTrue(wrap { true }(job))
            assertFalse(wrap { false }(job))
            assertSame(failure, assertThrows(IllegalStateException::class.java) { wrap { throw failure }(job) })
        }
        assertEquals(setOf("extended", "rejected", "error"), results("foundry.job.heartbeats"))
        assertEquals(setOf("succeeded", "lease_lost", "error"), results("foundry.job.completions"))
    }

    @ParameterizedTest
    @EnumSource(JobStatus::class, names = ["RETRY_WAIT", "FAILED", "NEEDS_RECONCILIATION"])
    fun `failures are counted by the status they were recorded with`(status: JobStatus) {
        val failure = IllegalStateException()
        val fail = metrics.failing { failed, cause -> status.takeIf { failed === job && cause === failure } }
        assertTrue(fail(job, failure))
        assertEquals(setOf(status.name.lowercase()), results("foundry.job.completions"))
        assertFalse(fail(job, IllegalStateException()), "null 은 lease 를 잃은 것이다")
        val broken = metrics.failing { _, _ -> throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { broken(job, failure) })
        assertEquals(setOf(status.name.lowercase(), "lease_lost", "error"), results("foundry.job.completions"))
    }

    @Test
    fun `released retries and reclaimed leases are counted one by one`() {
        val ready = recovered(JobStatus.READY)
        val changed = listOf(ready, ready, recovered(JobStatus.FAILED), recovered(JobStatus.NEEDS_RECONCILIATION))
        assertEquals(changed, metrics.reclaiming { changed }())
        // 재개하면 보류한 작업이 한꺼번에 나온다. 재시도로 세면 장애 경보가 울린다. 제출하다 막힌 작업은 시도를 쓴 재시도다
        val resumed = ready.copy(lastErrorCode = "PRODUCTION_HELD")
        val retried = ready.copy(lastErrorCode = "PRODUCTION_PAUSED")
        assertEquals(listOf(ready, resumed, retried), metrics.retrying { listOf(ready, resumed, retried) }())
        assertEquals(
            mapOf("ready null" to 2.0, "failed null" to 1.0, "needs_reconciliation null" to 1.0, "null null" to 2.0), counted(),
        )
        val failure = IllegalStateException()
        listOf(metrics.reclaiming { throw failure }, metrics.retrying { throw failure }).forEach {
            assertSame(failure, assertThrows(IllegalStateException::class.java) { it() })
        }
        assertEquals(6.0, counted().values.sum(), "되돌아간 묶음은 세지 않는다")
    }

    @Test
    fun `reclaimed leases share only job type and result labels across channels contents and jobs`() {
        val statuses = listOf(JobStatus.READY, JobStatus.FAILED, JobStatus.NEEDS_RECONCILIATION)
        val batch = statuses.flatMap { status ->
            List(2) {
                recovered(status).copy(
                    id = UUID.randomUUID(), channelId = UUID.randomUUID(), subjectVersion = 1,
                    revision = JobRevision(UUID.randomUUID(), UUID.randomUUID(), 1, UUID.randomUUID()),
                )
            }
        }
        metrics.reclaiming { batch }()
        val counters = registry.get("foundry.job.lease.reclaimed").counters().filter { it.count() > 0 }
        assertEquals(statuses.size, counters.size)
        for (status in statuses) {
            val result = status.name.lowercase()
            val counter = counters.single { it.id.getTag("result") == result }
            assertEquals(mapOf("job_type" to "discovery_run", "result" to result), counter.id.tags.associate { it.key to it.value })
            assertEquals(2.0, counter.count())
        }
    }

    /** 확인하지 못했으면 예외를 그대로 넘겨 offset 을 확정하지 못하게 해야 한다. */
    @Test
    fun `dead letters are counted by whether the broker confirmed them`() {
        val record = ConsumerRecord("topic", 0, 0L, "key", "{}")
        val sent = mutableListOf<List<Any>>()
        val publish = metrics.deadLettering("discovery-v1") { letter, role, field -> sent += listOf(letter, role, field) }
        publish(record, "discovery-v1", "schemaVersion")
        publish(record, "discovery-v1", "body")
        assertEquals(listOf("schemaVersion", "body").map { listOf(record, "discovery-v1", it) }, sent)
        assertEquals(mapOf("published unsupported_version" to 1.0, "published envelope_invalid" to 1.0), counted())

        val failure = IllegalStateException()
        val unconfirmed = metrics.deadLettering("discovery-v1") { _, _, _ -> throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { unconfirmed(record, "discovery-v1", "body") })
        assertEquals(1.0, counted()["unconfirmed envelope_invalid"])
        assertEquals(setOf("discovery-v1"), meters("foundry.dead.letters").map { it.id.getTag("consumer_role") }.toSet())
    }

    @Test
    fun `events without an acknowledgement are counted as failed`() {
        val events = List(3) { ClaimedEvent(UUID.randomUUID(), "workflow.events.v1", "key", "{}", Instant.EPOCH) }
        val acked = setOf(events[0].eventId)
        val window = Duration.ofSeconds(7)
        val publisher = metrics.publishing(EventPublisher { sent, within ->
            assertEquals(events to window, sent to within)
            acked
        })
        assertSame(acked, publisher.publish(events, window))
        assertEquals(mapOf("acked null" to 1.0, "failed null" to 2.0), counted())
    }

    /** 지표를 만들지 못해도 작업은 그대로 간다. */
    @Test
    fun `a broken registry changes nothing`(output: CapturedOutput) {
        val accept = metrics.accepting { AcceptResult.Accepted(job) }
        val heartbeat = metrics.heartbeating { true }
        val handler = RecordingHandler()
        val running = metrics.running(handler)
        val fail = metrics.failing { _, _ -> JobStatus.FAILED }
        val changed = listOf(recovered(JobStatus.READY))
        val scans = listOf(metrics.retrying { changed }, metrics.reclaiming { changed })
        val sent = mutableListOf<String>()
        val deadLetter = metrics.deadLettering("discovery-v1") { _, _, field -> sent += field }
        registry.clear()
        registry.config().meterFilter(object : MeterFilter {
            override fun map(id: Meter.Id) = error("broken")
        })
        assertTrue(accept(command.copy(occurredAt = Instant.now())) is AcceptResult.Accepted)
        assertTrue(heartbeat(job))
        running.run(job, Lease())
        assertEquals(listOf(job), handler.received)
        assertTrue(fail(job, IllegalStateException()))
        scans.forEach { assertEquals(changed, it()) }
        deadLetter(ConsumerRecord("topic", 0, 0L, "key", "{}"), "discovery-v1", "body")
        assertEquals(listOf("body"), sent)
        assertTrue("지표를 기록하지 못했습니다" in output.all)
    }

    private fun recovered(status: JobStatus) = Job(
        job.id, job.channelId, subjectVersion = 0, job.type, status, dispatchGeneration = 2, nextRunAt = Instant.EPOCH,
        lastErrorCode = null, traceId = job.traceId, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )

    private fun meters(name: String) = registry.meters.filter { it.id.name == name }

    /** 0 이 아닌 counter 의 result 와 reason. */
    private fun counted(): Map<String, Double> = registry.meters.filterIsInstance<Counter>().filter { it.count() > 0 }
        .associate { "${it.id.getTag("result")} ${it.id.getTag("reason")}" to it.count() }

    private fun results(name: String) =
        meters(name).filterIsInstance<Counter>().filter { it.count() == 1.0 }.map { it.id.getTag("result") }.toSet()
}
