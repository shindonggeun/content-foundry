package foundry

import foundry.adapter.kafka.JobCommandListener
import foundry.adapter.kafka.jobCommandContainer
import foundry.application.job.AcceptResult
import foundry.application.job.JobAcceptance
import foundry.application.job.JobCommand
import foundry.support.KafkaEnv
import foundry.support.RecordingExecutor
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.eventually
import foundry.support.startRole
import foundry.support.whileFailing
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
import org.springframework.kafka.event.ConsumerStoppedEvent
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TOPIC = "job.discovery.v1"
private const val ROLE = "discovery-v1"

/** 명령 수락과 offset 확정. P1-04, P1-05 와 P1-10 의 봉투 결함 */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class JobCommandKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val json: JsonMapper,
) {
    private val env = KafkaEnv(TOPIC)
    private val executor = RecordingExecutor()
    private val consumers = mutableListOf<Consumer>()

    @BeforeEach
    fun reset() = workflow.reset()

    /** 확정한 offset 앞의 모든 명령은 inbox 에 있다. */
    @AfterEach
    fun committedOffsetsAreRecorded() {
        consumers.forEach { it.container.stop() }
        val committed = env.committed(ROLE)
        val recorded = workflow.inbox().keys.map { "$it" }
        env.records(TOPIC).filter { it.offset() < committed[it.partition()] }.forEach {
            assertTrue(json.readTree(it.value())["eventId"].asString() in recorded, "${it.partition()}@${it.offset()}")
        }
    }

    /** P1-04. 다른 파티션은 계속 처리한다. */
    @Test
    fun `a rolled back command keeps its offset and holds back the commands behind it`() {
        val (failing, behind, other) = List(3) { workflow.startRun() }
        env.send(TOPIC, 0, listOf(failing, behind).map(workflow::envelope))
        env.send(TOPIC, 1, listOf(workflow.envelope(other)))
        val before = workflow.jobRow(failing)
        val tries = AtomicInteger()
        val consumer = consumer { role, command ->
            // spring-kafka 가 기본으로 재시도하지 않는 예외도 레코드를 넘기지 않는다
            if (command.jobId == failing.id && tries.incrementAndGet() == 2) throw ClassCastException()
            acceptance.accept(role, command)
        }
        workflow.jdbc.whileFailing("INSERT", "job_attempts", "NEW.job_id = '${failing.id}'") {
            consumer.container.start()
            eventually { tries.get() >= 2 && env.committed(ROLE) == listOf(0L, 1L) }
            assertEquals(mapOf(workflow.eventId(other) to "ACCEPTED"), workflow.inbox())
            assertEquals(before, workflow.jobRow(failing))
            assertEquals(0, workflow.attempts(failing))
            assertEquals(listOf(other.id), executor.submitted.map { it.id })
        }
        eventually { env.committed(ROLE) == listOf(2L, 1L) }
        val accepted = listOf(failing, behind, other).associate { workflow.eventId(it) to "ACCEPTED" }
        assertEquals(accepted, workflow.inbox())
        assertEquals(1, workflow.attempts(failing))
        eventually { executor.submitted.map { it.id } == listOf(other, failing, behind).map { it.id } }
    }

    /** P1-05. 넘기지 못한 실행은 lease 만료로 복구한다(#21). */
    @Test
    fun `a command committed before its offset is acknowledged once it comes back`() {
        val job = workflow.startRun()
        env.send(TOPIC, 0, listOf(workflow.envelope(job)))
        val committed = CountDownLatch(1)
        val die = CountDownLatch(1)
        val dying = consumer { role, command ->
            acceptance.accept(role, command)
            committed.countDown()
            die.await()
            error("종료")
        }
        dying.container.start()
        assertTrue(committed.await(10, TimeUnit.SECONDS))
        val leased = workflow.jobRow(job)
        assertEquals(listOf("RUNNING", "1"), listOf(leased["status"].asString(), leased["attempt"].asString()))
        dying.container.stop(false)
        die.countDown()
        dying.awaitStopped()
        assertEquals(listOf(0L, 0L), env.committed(ROLE))

        val results = mutableListOf<AcceptResult>()
        consumer { role, command -> acceptance.accept(role, command).also(results::add) }.container.start()
        eventually { env.committed(ROLE) == listOf(1L, 0L) }
        assertEquals(listOf<AcceptResult>(AcceptResult.Duplicate), results)
        assertEquals(leased, workflow.jobRow(job), "lease 와 시도 횟수가 그대로다")
        assertEquals(1, workflow.attempts(job))
        assertEquals(mapOf(workflow.eventId(job) to "ACCEPTED"), workflow.inbox())
        assertEquals(1, workflow.jdbc.sql("SELECT count(*) FROM jobs").query(Int::class.java).single())
        assertEquals(0, executor.submitted.size)
    }

    /** P1-10 의 앞부분. DLT 로 옮기는 것은 #21 이다. */
    @Test
    fun `a broken envelope stops the container and keeps its offset`(output: CapturedOutput) {
        val (first, last) = List(2) { workflow.startRun() }
        env.send(TOPIC, 0, listOf(workflow.envelope(first), """{"payload":"PRIVATE-BODY""", workflow.envelope(last)))
        repeat(2) {
            // 다시 띄워도 같은 레코드에서 멈춘다
            val consumer = consumer()
            consumer.container.start()
            consumer.awaitStopped()
            assertFalse(consumer.container.isInExpectedState)
            assertEquals(listOf(1L, 0L), env.committed(ROLE))
        }
        assertEquals(mapOf(workflow.eventId(first) to "ACCEPTED"), workflow.inbox())
        assertEquals(listOf(first.id), executor.submitted.map { it.id })
        val errors = output.all.lines().filter { " ERROR " in it }
        assertEquals(2, errors.size, errors.toString())
        assertTrue(errors.all { "record=${env.settings.topic(TOPIC)}-0@1 field=body" in it }, errors.toString())
        assertFalse("PRIVATE-BODY" in output.all)
    }

    /** 앱이 만드는 relay 와 구독으로 접수부터 실행기까지 잇는다. */
    @Test
    fun `an accepted run reaches the executor through both roles`() {
        val job = workflow.startRun()
        startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms").use {
            startRole(env, "worker", beans = listOf(RecordingExecutor::class)).use { worker ->
                val executor = worker.getBean(RecordingExecutor::class.java)
                eventually { executor.submitted.isNotEmpty() }
                val submitted = executor.submitted.single()
                val row = workflow.jobRow(job)
                assertEquals(job.id, submitted.id)
                assertEquals("${submitted.leaseToken}", row["lease_token"].asString())
                assertEquals(setOf("requestId"), submitted.input.keys)
                assertEquals(submitted.input["requestId"], row.at("/input/requestId").asString())
            }
        }
        assertEquals(1L, env.committed(ROLE).sum())
        assertEquals("SENT", workflow.outboxStatus(workflow.eventId(job)))
    }

    private fun consumer(accept: (String, JobCommand) -> AcceptResult = acceptance::accept) =
        Consumer(jobCommandContainer(env.settings, JobCommandListener(executor, json, accept))).also(consumers::add)

    private class Consumer(val container: KafkaMessageListenerContainer<String, String>) {
        private val stopped = CountDownLatch(1)

        init {
            container.setApplicationEventPublisher { if (it is ConsumerStoppedEvent) stopped.countDown() }
        }

        /** 연결을 닫을 때까지 기다린다. 그 뒤에는 offset 이 더 바뀌지 않는다. */
        fun awaitStopped() = assertTrue(stopped.await(10, TimeUnit.SECONDS))
    }
}
