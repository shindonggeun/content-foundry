package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobJoin
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.Job
import foundry.support.KafkaEnv
import foundry.support.TestConsumer
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.assertCommittedAreRecorded
import foundry.support.eventually
import foundry.support.noDeadLetters
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.json.JsonMapper

private const val TOPIC = "workflow.events.v1"
private const val ROLE = "orchestrator-v1"

/** orchestrator 의 결과 이벤트 구독과 offset 확정. 봉투 결함은 DeadLetterKafkaTest 에 있다. */
@WorkflowTest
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

    private fun consumer() =
        TestConsumer(workflowEventContainer(env.settings, WorkflowEventListener(json, noDeadLetters, join::handle))).also(consumers::add)

    /** 수락하고 끝낸 뒤 relay 가 보낼 결과 이벤트를 돌려준다. */
    private fun finish(job: Job): String {
        val accepted = acceptance.accept(workflow.command(job)) as AcceptResult.Accepted
        check(completion.succeed(accepted.job))
        return workflow.envelope(workflow.resultId(job))
    }
}
