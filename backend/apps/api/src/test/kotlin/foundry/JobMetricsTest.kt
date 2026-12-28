package foundry

import foundry.adapter.metrics.JobMetrics
import foundry.application.job.AcceptResult
import foundry.application.job.AcceptedJob
import foundry.application.job.ClaimedEvent
import foundry.application.job.EventPublisher
import foundry.application.job.IgnoreReason
import foundry.application.job.JobCommand
import foundry.application.job.JobType
import foundry.application.job.Lease
import foundry.application.withLogContext
import foundry.support.RecordingHandler
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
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
        metrics.publishing { _, _ -> emptySet() }
        assertEquals(3 + IgnoreReason.entries.size, meters("foundry.job.commands").size)
        assertEquals(setOf("returned", "threw", "lease_lost"), meters("foundry.job.run").map { it.id.getTag("outcome") }.toSet())
        assertEquals(6, listOf("foundry.job.heartbeats", "foundry.job.completions").flatMap(::meters).size)
        assertEquals(2, meters("foundry.outbox.published").size)
        assertEquals(1, meters("foundry.job.queue.wait").size)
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
        val waits = { registry.get("foundry.job.queue.wait").timer() }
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
        registry.clear()
        registry.config().meterFilter(object : MeterFilter {
            override fun map(id: Meter.Id) = error("broken")
        })
        assertTrue(accept(command.copy(occurredAt = Instant.now())) is AcceptResult.Accepted)
        assertTrue(heartbeat(job))
        running.run(job, Lease())
        assertEquals(listOf(job), handler.received)
        assertTrue("지표를 기록하지 못했습니다" in output.all)
    }

    private fun meters(name: String) = registry.meters.filter { it.id.name == name }

    /** 0 이 아닌 counter 의 result 와 reason. */
    private fun counted(): Map<String, Double> = registry.meters.filterIsInstance<Counter>().filter { it.count() > 0 }
        .associate { "${it.id.getTag("result")} ${it.id.getTag("reason")}" to it.count() }

    private fun results(name: String) =
        meters(name).filterIsInstance<Counter>().filter { it.count() == 1.0 }.map { it.id.getTag("result") }.toSet()
}
