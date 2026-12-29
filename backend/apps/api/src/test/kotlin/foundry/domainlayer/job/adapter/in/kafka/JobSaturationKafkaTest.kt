package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.application.service.ExecutionSlots
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobRunner
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobType
import foundry.support.KafkaEnv
import foundry.support.RecordingHandler
import foundry.support.TestConsumer
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.assertCommittedAreRecorded
import foundry.support.eventually
import foundry.support.noDeadLetters
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.kafka.event.ConsumerPausedEvent
import org.springframework.kafka.event.ConsumerResumedEvent
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

private const val TOPIC = "job.discovery.v1"
private const val ROLE = "discovery-v1"

/** 실행 자리가 모두 찼을 때의 구독과 offset. P1-09 */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class JobSaturationKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val json: JsonMapper,
    completion: JobCompletion,
) {
    private val env = KafkaEnv(TOPIC)
    private val runner = JobRunner(
        completion::heartbeat, completion::succeed, { job, failure -> completion.fail(job, failure) != null },
        leaseTtl = Duration.ofSeconds(60), heartbeatInterval = Duration.ofSeconds(15),
        shutdownGrace = Duration.ofSeconds(10), heartbeatThreads = 2,
    )
    private lateinit var consumer: TestConsumer

    @BeforeEach
    fun reset() = workflow.reset()

    @AfterEach
    fun committedOffsetsAreRecorded() {
        consumer.container.stop()
        runner.close()
        assertCommittedAreRecorded(env, TOPIC, ROLE, workflow)
    }

    @Test
    fun `a full worker stops taking commands and continues in order when a slot frees`(output: CapturedOutput) {
        val jobs = List(5) { workflow.startRun() }
        val (a, b, c, d, e) = jobs
        val finish = jobs.associate { it.id to CountDownLatch(1) }
        val running = AtomicInteger()
        val most = AtomicInteger()
        val handler = RecordingHandler { job, _ ->
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            finish.getValue(job.id).await()
            running.decrementAndGet()
        }
        fun consumer(): TestConsumer {
            val slots = ExecutionSlots(2)
            val listener = JobCommandListener(JobType.DISCOVERY_RUN, json, slots, noDeadLetters, acceptance::accept) { job, slot ->
                runner.start(job, handler, slot)
            }
            return TestConsumer(jobCommandContainer(env.settings, listener))
        }
        consumer = consumer()
        env.send(TOPIC, 0, listOf(a, b).map(workflow::envelope))
        consumer.container.start()
        eventually { running.get() == 2 && consumer.container.isContainerPaused }

        // 멈춘 뒤에 온 명령은 수락하지 않고 offset 도 그대로다
        env.send(TOPIC, 0, listOf(c, d).map(workflow::envelope))
        env.send(TOPIC, 1, listOf(workflow.envelope(e)))
        assertEquals(listOf(2L, 0L), env.committed(ROLE))
        assertEquals(listOf(a, b).associate { workflow.eventId(it) to "ACCEPTED" }, workflow.inbox())
        assertEquals(setOf("READY"), listOf(c, d, e).map(workflow::status).toSet())
        assertEquals(emptyList<Any>(), consumer.events.filterIsInstance<ConsumerResumedEvent>())

        finish.getValue(a.id).countDown()
        eventually { handler.received.size == 3 }
        val changes = consumer.events.filter { it is ConsumerPausedEvent || it is ConsumerResumedEvent }
        assertEquals(listOf(ConsumerPausedEvent::class, ConsumerResumedEvent::class), changes.take(2).map { it::class })

        finish.values.forEach { it.countDown() }
        eventually { jobs.all { workflow.status(it) == "SUCCEEDED" } }
        assertFalse("다시 시도합니다" in output.all)
        // 재개가 다음 확정을 삼킬 수 있다. 건너뛴 것이 아니므로 다시 받으면 실행 없이 끝까지 확정된다
        consumer.container.stop()
        assertCommittedAreRecorded(env, TOPIC, ROLE, workflow)
        consumer = consumer().also { it.container.start() }
        eventually { env.committed(ROLE) == listOf(4L, 1L) }
        assertEquals(jobs.associate { workflow.eventId(it) to "ACCEPTED" }, workflow.inbox())
        assertEquals(List(5) { 1 }, jobs.map(workflow::attempts))
        assertEquals(2, most.get())
        // 실행 스레드의 시작은 서로 앞설 수 있어 수락한 순서로 본다
        val accepted = listOf(a, b, c, d).map(::started)
        assertEquals(accepted.sorted(), accepted, "같은 파티션은 순서대로")
        // 자리가 비기 전에는 아무것도 수락하지 않았다
        val freed = minOf(ended(a), ended(b))
        listOf(c, d, e).forEach { assertTrue(started(it) > freed, "$it") }
    }

    private fun started(job: Job): Instant = time(job, "started_at")

    private fun ended(job: Job): Instant = time(job, "ended_at")

    private fun time(job: Job, column: String): Instant =
        workflow.jdbc.sql("SELECT $column FROM job_attempts WHERE job_id = ?").param(job.id)
            .query(OffsetDateTime::class.java).single().toInstant()
}
