package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.appendCommand
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.support.KafkaEnv
import foundry.support.RecordingHandler
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addChannel
import foundry.support.assertCommittedAreRecorded
import foundry.support.eventually
import foundry.support.startRole
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

private const val COMMANDS = "job.discovery.v1"
private const val EVENTS = "workflow.events.v1"
private const val ROLE = "discovery-v1"

/** P3-50. 한 파티션에 정지한 채널과 정지하지 않은 채널의 명령이 섞여 있다. */
@WorkflowTest
class HeldCommandKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val pauses: ProductionPauseStore,
    private val transactions: TransactionTemplate,
) {
    private val env = KafkaEnv(COMMANDS, EVENTS)

    @BeforeEach
    fun reset() = workflow.reset()

    @AfterEach
    fun resume() {
        pauses.change(ProductionPause.Channel(workflow.channel), false)
        assertCommittedAreRecorded(env, COMMANDS, ROLE, workflow)
    }

    @Test
    fun `commands behind a paused channel run at once and the held ones run once after resume`() {
        val other = workflow.jdbc.addChannel()
        val held = List(2) { start(workflow.channel) }
        val behind = List(2) { start(other) }
        pauses.change(ProductionPause.Channel(workflow.channel), true)
        env.send(COMMANDS, 0, held.zip(behind).flatMap { it.toList() }.map(workflow::envelope))
        val handler = RecordingHandler()
        startRole(env, "worker", handler = handler).use {
            eventually { behind.all { workflow.status(it) == "SUCCEEDED" } && env.committed(ROLE)[0] == 4L }
            assertEquals(behind.map { it.id }, handler.received.map { it.id })
            assertEquals(held.map { "RETRY_WAIT" to 0 }, held.map { workflow.status(it) to workflow.attempts(it) })

            // 때가 됐어도 정지한 동안에는 스캔이 명령을 내지 않는다
            held.forEach(workflow::makeDue)
            val witness = start(other)
            workflow.change(witness, "status = 'RETRY_WAIT', next_run_at = now()")
            startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms", "--foundry.recovery.poll-interval=100ms").use {
                eventually { workflow.status(witness) == "SUCCEEDED" }
                assertEquals(listOf(1, 1), held.map { workflow.commands(it).size })
                pauses.change(ProductionPause.Channel(workflow.channel), false)
                eventually { held.all { workflow.status(it) == "SUCCEEDED" } }
            }
            assertEquals((held + behind + witness).map { it.id }.sorted(), handler.received.map { it.id }.sorted())
        }
        held.forEach {
            assertEquals(listOf("SUCCEEDED"), workflow.outcomes(it))
            assertEquals(2, workflow.commands(it).size)
        }
    }

    private fun start(channel: UUID): Job = transactions.execute {
        val id = UUID.randomUUID()
        jobs.insertReady(NewJob(id, channel, JobType.DISCOVERY_RUN, mapOf("requestId" to "$id"), "trace-$id"))
            .also { outbox.appendCommand(it) }
    }!!
}
