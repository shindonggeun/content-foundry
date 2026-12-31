package foundry.domainlayer.job.adapter.out.metrics

import foundry.domainlayer.job.application.port.out.EventPublisher
import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.service.JobAcceptance.Companion.PRODUCTION_PAUSED
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.DeadLetterReason
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.error.kinds
import foundry.global.metrics.label
import foundry.global.metrics.recording
import foundry.global.metrics.seconds
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.apache.kafka.clients.consumer.ConsumerRecord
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
            listOf("accepted", "held", "duplicate", "error").forEach { commands(type, it) }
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
                    AcceptResult.Held -> commands(command.type, "held").increment()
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
        return object : JobHandler by handler {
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
        counting(COMPLETIONS, "succeeded", "lease_lost", succeed)

    /** 실패를 적은 상태로 센다. 작업 실행기는 적었는지만 알면 되므로 false 는 [completing] 과 같다. */
    fun failing(fail: (AcceptedJob, Throwable) -> JobStatus?): (AcceptedJob, Throwable) -> Boolean {
        fun counter(type: JobType, result: String) = registry.counter(COMPLETIONS, "job_type", type.label, "result", result)
        JobType.entries.forEach { type ->
            listOf(JobStatus.RETRY_WAIT, JobStatus.FAILED, JobStatus.NEEDS_RECONCILIATION).forEach { counter(type, it.label) }
        }
        return { job, failure ->
            var result = "error"
            try {
                val recorded = fail(job, failure)
                result = recorded?.label ?: "lease_lost"
                if (recorded != null) log.info("작업의 실패를 적었습니다 status={}", recorded)
                recorded != null
            } finally {
                recording { counter(job.type, result).increment() }
            }
        }
    }

    /** 때가 된 재시도에 새 명령을 낸 수. 사람이 낸 재시도와, 정지해서 미뤘다가 재개한 작업은 장애가 아니라 세지 않는다. */
    fun retrying(release: () -> List<Job>): () -> List<Job> {
        fun counter(type: JobType) = registry.counter("foundry.job.retries", "job_type", type.label)
        JobType.entries.forEach(::counter)
        return {
            release().onEach { if (it.lastErrorCode != PRODUCTION_PAUSED) recording { counter(it.type).increment() } }
        }
    }

    /** 만료된 lease 를 회수한 수와 회수한 뒤의 상태. */
    fun reclaiming(reclaim: () -> List<Job>): () -> List<Job> {
        fun counter(type: JobType, result: JobStatus) =
            registry.counter("foundry.job.lease.reclaimed", "job_type", type.label, "result", result.label)
        JobType.entries.forEach { type ->
            listOf(JobStatus.READY, JobStatus.FAILED, JobStatus.NEEDS_RECONCILIATION).forEach { counter(type, it) }
        }
        return { reclaim().onEach { recording { counter(it.type, it.status).increment() } } }
    }

    /**
     * DLT 로 옮긴 수와 옮겼는지 확인하지 못한 수. 확인하지 못한 레코드는 다시 받으므로 여러 번 센다.
     *
     * @param consumerRole [publish] 를 쓰는 구독의 역할
     */
    fun deadLettering(
        consumerRole: String,
        publish: (ConsumerRecord<String, String>, String, String) -> Unit,
    ): (ConsumerRecord<String, String>, String, String) -> Unit {
        fun counter(role: String, reason: DeadLetterReason, result: String) =
            registry.counter("foundry.dead.letters", "consumer_role", role, "reason", reason.label, "result", result)
        DeadLetterReason.entries.forEach { reason ->
            listOf("published", "unconfirmed").forEach { counter(consumerRole, reason, it) }
        }
        return { record, role, field ->
            var result = "unconfirmed"
            try {
                publish(record, role, field)
                result = "published"
            } finally {
                recording { counter(role, DeadLetterReason.of(field), result).increment() }
            }
        }
    }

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
        const val COMPLETIONS = "foundry.job.completions"
        val WAIT_BUCKETS = seconds(0.1, 0.5, 1.0, 5.0, 15.0, 60.0, 300.0, 900.0)
        val RUN_BUCKETS = seconds(1.0, 5.0, 15.0, 60.0, 300.0, 900.0, 3600.0)
    }
}
