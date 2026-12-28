package foundry.adapter.metrics

import foundry.application.job.AcceptResult
import foundry.application.job.AcceptedJob
import foundry.application.job.EventPublisher
import foundry.application.job.IgnoreReason
import foundry.application.job.JobCommand
import foundry.application.job.JobHandler
import foundry.application.job.JobType
import foundry.application.job.Lease
import foundry.application.kinds
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * 작업과 outbox 발행을 감싸 잰다. 감싼 함수는 원래의 반환값과 예외를 그대로 넘긴다.
 *
 * 감쌀 때 미터를 모두 만들어 둔다. 처음 생긴 counter 는 이미 1 이라 `rate` 와 `increase` 가 첫 건을 세지 못한다.
 */
class JobMetrics(private val registry: MeterRegistry) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 결과와 대기 시간을 재고 로그에 남긴다. 컨테이너가 남기는 재시도 로그에는 traceId 가 없다. */
    fun accepting(accept: (JobCommand) -> AcceptResult): (JobCommand) -> AcceptResult {
        JobType.entries.forEach { type ->
            listOf("accepted", "duplicate", "error").forEach { commands(type, it) }
            IgnoreReason.entries.forEach { commands(type, "ignored", it.label) }
            queueWait(type)
        }
        return { command ->
            val result = try {
                accept(command)
            } catch (failure: Throwable) {
                recording { commands(command.type, "error").increment() }
                log.warn("명령을 수락하지 못했습니다 cause={}", failure.kinds())
                throw failure
            }
            recording {
                when (result) {
                    is AcceptResult.Accepted -> {
                        commands(command.type, "accepted").increment()
                        // 다른 프로세스의 시계라 앞설 수 있다
                        command.occurredAt?.let {
                            queueWait(command.type).record(maxOf(Duration.between(it, Instant.now()), Duration.ZERO))
                        }
                    }
                    is AcceptResult.Ignored -> commands(command.type, "ignored", result.reason.label).increment()
                    AcceptResult.Duplicate -> commands(command.type, "duplicate").increment()
                }
            }
            if (result is AcceptResult.Accepted) log.info("명령을 수락했습니다 attempt={}", result.job.attempt)
            result
        }
    }

    /** 실행을 시작한 것을 로그에 남기고 걸린 시간을 잰다. */
    fun running(handler: JobHandler): JobHandler {
        listOf("returned", "threw", "lease_lost").forEach { runs(handler.type, it) }
        return object : JobHandler {
            override val type = handler.type

            override fun run(job: AcceptedJob, lease: Lease) {
                log.info("작업을 시작합니다 type={} attempt={}", job.type, job.attempt)
                val started = System.nanoTime()
                var outcome = "threw"
                try {
                    handler.run(job, lease)
                    outcome = "returned"
                } finally {
                    val elapsed = System.nanoTime() - started
                    recording { runs(type, if (lease.lost) "lease_lost" else outcome).record(elapsed, TimeUnit.NANOSECONDS) }
                }
            }
        }
    }

    fun heartbeating(heartbeat: (AcceptedJob) -> Boolean): (AcceptedJob) -> Boolean =
        counting("foundry.job.heartbeats", "extended", "rejected", heartbeat)

    fun completing(succeed: (AcceptedJob) -> Boolean): (AcceptedJob) -> Boolean =
        counting("foundry.job.completions", "succeeded", "lease_lost", succeed)

    /** ACK 받지 못한 이벤트는 다시 나가므로 같은 이벤트를 여러 번 셀 수 있다. */
    fun publishing(publisher: EventPublisher): EventPublisher {
        val (acked, failed) = listOf("acked", "failed").map { registry.counter("foundry.outbox.published", "result", it) }
        return EventPublisher { events, sendWithin ->
            publisher.publish(events, sendWithin).also {
                recording {
                    acked.increment(it.size.toDouble())
                    failed.increment((events.size - it.size).toDouble())
                }
            }
        }
    }

    private fun counting(
        name: String, yes: String, no: String, call: (AcceptedJob) -> Boolean,
    ): (AcceptedJob) -> Boolean {
        fun counter(type: JobType, result: String) = registry.counter(name, "job_type", type.label, "result", result)
        JobType.entries.forEach { type -> listOf(yes, no, "error").forEach { counter(type, it) } }
        return { job ->
            var result = "error"
            try {
                call(job).also { result = if (it) yes else no }
            } finally {
                recording { counter(job.type, result).increment() }
            }
        }
    }

    private fun commands(type: JobType, result: String, reason: String = "none") =
        registry.counter("foundry.job.commands", "job_type", type.label, "result", result, "reason", reason)

    private fun queueWait(type: JobType) = Timer.builder("foundry.job.queue.wait").tag("job_type", type.label)
        .serviceLevelObjectives(*WAIT_BUCKETS).register(registry)

    private fun runs(type: JobType, outcome: String) = Timer.builder("foundry.job.run")
        .tags("job_type", type.label, "outcome", outcome).serviceLevelObjectives(*RUN_BUCKETS).register(registry)

    private companion object {
        val WAIT_BUCKETS = seconds(0.1, 0.5, 1.0, 5.0, 15.0, 60.0, 300.0, 900.0)
        val RUN_BUCKETS = seconds(1.0, 5.0, 15.0, 60.0, 300.0, 900.0, 3600.0)
    }
}

internal fun seconds(vararg values: Double): Array<Duration> =
    values.map { Duration.ofMillis((it * 1000).toLong()) }.toTypedArray()
