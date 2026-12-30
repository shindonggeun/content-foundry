package foundry.domainlayer.job.adapter.out.metrics

import foundry.domainlayer.job.adapter.out.persistence.OPEN_STATUSES
import foundry.domainlayer.job.adapter.out.persistence.OpenJobs
import foundry.domainlayer.job.adapter.out.persistence.WorkflowStats
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.error.kinds
import foundry.global.metrics.MetricsSettings
import foundry.global.metrics.StateProbe
import foundry.global.metrics.label
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * DB 의 작업과 outbox 상태를 주기적으로 읽어 gauge 로 낸다. orchestrator 가 여럿이면 모두 같은 값을 낸다.
 *
 * 읽지 못한 값은 0 이 아니라 NaN 이다. 0 이면 밀린 작업이 없는 것으로 보인다.
 */
class WorkflowStateGauges(
    private val settings: MetricsSettings,
    private val registry: MeterRegistry,
    private val read: () -> WorkflowStats,
    private val clock: Clock = Clock.systemUTC(),
    private val probes: List<StateProbe> = emptyList(),
) : SmartLifecycle {
    private class Sample(val stats: WorkflowStats, val readAt: Instant)

    private val log = LoggerFactory.getLogger(javaClass)
    private val failures = registry.counter("foundry.state.sample.failures")
    private val duration = registry.timer("foundry.state.sample")

    @Volatile
    private var sample: Sample? = null

    @Volatile
    private var succeededAt = Instant.EPOCH

    @Volatile
    private var executor: ScheduledExecutorService? = null

    init {
        // null 은 이 버전이 모르는 종류다
        (JobType.entries + null).forEach { type ->
            val label = type?.label ?: "other"
            OPEN_STATUSES.forEach { status ->
                val tags = arrayOf("job_type", label, "status", status.label)
                gauge("foundry.jobs", tags) { it.of(type, status).sumOf(OpenJobs::count).toDouble() }
                gauge("foundry.jobs.oldest.age", tags, "seconds") { it.of(type, status).maxOfOrNull(OpenJobs::oldestSeconds) ?: 0.0 }
            }
            gauge("foundry.jobs.lease.expired", arrayOf("job_type", label)) { stats ->
                stats.of(type, JobStatus.RUNNING).sumOf(OpenJobs::expiredLeases).toDouble()
            }
        }
        gauge("foundry.outbox.pending") { it.pendingEvents.toDouble() }
        gauge("foundry.outbox.oldest.pending.age", unit = "seconds") { it.oldestPendingSeconds }
        Gauge.builder("foundry.state.sample.timestamp") { succeededAt.epochSecond }.baseUnit("seconds").register(registry)
    }

    override fun start() {
        if (settings.port == null) return
        val interval = settings.stateInterval.toMillis()
        executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "workflow-state") }
            .apply { scheduleWithFixedDelay(::sampleAll, interval, interval, TimeUnit.MILLISECONDS) }
    }

    /** 읽기만 하므로 끝나기를 기다리지 않는다. */
    override fun stop() {
        executor?.shutdownNow()
        executor = null
    }

    override fun isRunning() = executor != null

    private fun sampleAll() {
        sample()
        for (probe in probes) {
            try {
                probe.sample()
            } catch (failure: Throwable) {
                log.warn("추가 상태를 읽지 못했습니다 cause={}", failure.kinds())
            }
        }
    }

    fun sample() {
        try {
            val stats = duration.recordCallable(read)!!
            val now = clock.instant()
            sample = Sample(stats, now)
            succeededAt = now
        } catch (failure: Throwable) {
            // 밖으로 던지면 executor 가 다음 주기부터 조용히 돌지 않는다
            sample = null
            failures.increment()
            log.warn("작업 상태를 읽지 못했습니다. 다음 주기에 다시 합니다 cause={}", failure.kinds())
        }
    }

    /** 읽는 스레드가 멈추면 실패도 남지 않으므로, 세 주기가 지난 값은 쓰지 않는다. */
    private fun current(): WorkflowStats? =
        sample?.takeIf { Duration.between(it.readAt, clock.instant()) <= settings.stateInterval.multipliedBy(3) }?.stats

    private fun gauge(name: String, tags: Array<String> = emptyArray(), unit: String? = null, value: (WorkflowStats) -> Double) {
        Gauge.builder(name) { current()?.let(value) ?: Double.NaN }.tags(*tags).baseUnit(unit).register(registry)
    }

    private fun WorkflowStats.of(type: JobType?, status: JobStatus) = jobs.filter { it.type == type && it.status == status }
}
