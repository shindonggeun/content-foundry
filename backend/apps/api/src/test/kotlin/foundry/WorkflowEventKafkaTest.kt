package foundry

import foundry.adapter.kafka.WorkflowEventListener
import foundry.adapter.kafka.workflowEventContainer
import foundry.application.job.AcceptResult
import foundry.application.job.Job
import foundry.application.job.JobAcceptance
import foundry.application.job.JobCompletion
import foundry.application.job.JobJoin
import foundry.support.KafkaEnv
import foundry.support.TestConsumer
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.assertCommittedAreRecorded
import foundry.support.eventually
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import tools.jackson.databind.json.JsonMapper

private const val TOPIC = "workflow.events.v1"
private const val ROLE = "orchestrator-v1"

/** orchestrator 의 결과 이벤트 구독과 offset 확정. */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class WorkflowEventKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val join: JobJoin,
    private val json: JsonMapper,
) {
    private val env = KafkaEnv(TOPIC)
    private val consumers = mutableListOf<TestConsumer>()

    @BeforeEach
    fun reset() = workflow.reset()

    @AfterEach
    fun committedOffsetsAreRecorded() {
        consumers.forEach { it.container.stop() }
        assertCommittedAreRecorded(env, TOPIC, ROLE, workflow)
    }

    @Test
    fun `a repeated event opens the waiting job once`() {
        val dag = workflow.startDag()
        val (a, b) = listOf(finish(dag.a), finish(dag.b))
        env.send(TOPIC, 0, listOf(a, b, a, b))
        consumer().container.start()
        eventually { env.committed(ROLE) == listOf(4L, 0L) }
        assertEquals(listOf(dag.a, dag.b).associate { workflow.resultId(it) to "ACCEPTED" }, workflow.inbox(ROLE))
        assertEquals("READY", workflow.status(dag.next))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED"), workflow.outbox(dag.next))
    }

    /** 새 종류를 먼저 보내기 시작해도 뒤의 결과가 막히지 않는다. */
    @Test
    fun `an unknown event is recorded and does not hold back the ones behind it`() {
        val dag = workflow.startDag()
        val unknown = workflow.addEvent(TOPIC)
        env.send(TOPIC, 0, listOf(workflow.envelope(unknown), finish(dag.a), finish(dag.b)))
        consumer().container.start()
        eventually { env.committed(ROLE) == listOf(3L, 0L) }
        assertEquals("UNKNOWN_EVENT_TYPE", workflow.inbox(ROLE)[unknown])
        assertEquals("READY", workflow.status(dag.next))
    }

    @ParameterizedTest
    @ValueSource(strings = ["body", "jobId", "eventType"])
    fun `a broken event stops the container and keeps its offset`(field: String, output: CapturedOutput) {
        val dag = workflow.startDag()
        val (a, b) = listOf(finish(dag.a), finish(dag.b))
        val broken = when (field) {
            "body" -> """{"payload":"PRIVATE-BODY"""
            "jobId" -> b.replace("\"jobId\": \"${dag.b.id}\"", "\"jobId\": null")
            else -> b.replace("JOB_SUCCEEDED", "PRIVATE-BODY")
        }
        assertFalse(broken == b)
        env.send(TOPIC, 0, listOf(a, broken, b))
        repeat(2) {
            // 다시 띄워도 같은 레코드에서 멈춘다
            val consumer = consumer()
            consumer.container.start()
            consumer.awaitStopped()
            assertEquals(listOf(1L, 0L), env.committed(ROLE))
        }
        assertEquals(mapOf(workflow.resultId(dag.a) to "ACCEPTED"), workflow.inbox(ROLE))
        val errors = output.all.lines().filter { " ERROR " in it && "WorkflowEventListener" in it }
        assertEquals(2, errors.size, errors.toString())
        assertTrue(errors.all { "record=${env.settings.topic(TOPIC)}-0@1 field=$field" in it }, errors.toString())
        assertFalse("PRIVATE-BODY" in output.all)
    }

    private fun consumer() =
        TestConsumer(workflowEventContainer(env.settings, WorkflowEventListener(json, join::handle))).also(consumers::add)

    /** 수락하고 끝낸 뒤 relay 가 보낼 결과 이벤트를 돌려준다. */
    private fun finish(job: Job): String {
        val accepted = acceptance.accept(workflow.command(job)) as AcceptResult.Accepted
        check(completion.succeed(accepted.job))
        return workflow.envelope(workflow.resultId(job))
    }
}
