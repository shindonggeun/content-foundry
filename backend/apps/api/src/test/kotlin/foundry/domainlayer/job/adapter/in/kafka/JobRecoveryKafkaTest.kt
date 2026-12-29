package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.application.service.ExecutionSlots
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.domain.model.AcceptedJob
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
import foundry.support.partitions
import foundry.support.startRole
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

private const val COMMANDS = "job.discovery.v1"
private const val EVENTS = "workflow.events.v1"
private const val ROLE = "discovery-v1"

/** 수락한 worker 가 사라진 작업을 다른 worker 가 끝낸다. P1-06, P1-07 */
@WorkflowTest
class JobRecoveryKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val json: JsonMapper,
) {
    private val env = KafkaEnv(COMMANDS, EVENTS)

    @BeforeEach
    fun reset() = workflow.reset()

    @AfterEach
    fun committedOffsetsAreRecorded() {
        assertCommittedAreRecorded(env, COMMANDS, ROLE, workflow)
        assertCommittedAreRecorded(env, EVENTS, "orchestrator-v1", workflow)
    }

    /** P1-06. offset 은 확정됐지만 실행 스레드에 넘기지 못했다. */
    @Test
    fun `a job that was acknowledged but never started is finished by another worker`() {
        val job = workflow.startRun()
        env.send(COMMANDS, 0, listOf(workflow.envelope(job)))
        val slots = ExecutionSlots(1)
        val listener = JobCommandListener(JobType.DISCOVERY_RUN, json, slots, noDeadLetters, acceptance::accept) { _, _ ->
            throw RejectedExecutionException()
        }
        val dying = TestConsumer(jobCommandContainer(env.settings, listener))
        dying.container.start()
        eventually { env.committed(ROLE) == listOf(1L, 0L) }
        dying.container.stop()
        dying.awaitStopped()
        assertEquals("RUNNING", workflow.status(job))

        assertFinishedByNext(job)
    }

    /** P1-07. 종료 유예가 끝나 실행을 중단한다. 강제 종료와 같이 DB 에 아무것도 적지 않는다. */
    @Test
    fun `a job interrupted by the shutdown of its worker is finished by another one`() {
        val job = workflow.startRun()
        env.send(COMMANDS, 0, listOf(workflow.envelope(job)))
        val running = CountDownLatch(1)
        val stuck = RecordingHandler { _, _ -> running.countDown(); CountDownLatch(1).await() }
        startRole(env, "worker", "--foundry.worker.shutdown-grace=0s", handler = stuck).use {
            assertTrue(running.await(30, TimeUnit.SECONDS))
        }
        assertEquals("RUNNING", workflow.status(job))
        assertEquals(listOf(null), workflow.outcomes(job))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED"), workflow.outbox(job))

        assertFinishedByNext(job)
    }

    /**
     * P1-07. 두 작업을 실행하는 worker 의 파티션이 하나씩 나뉜다. 하나는 남고 하나는 옮겨 가므로 두 경우를 함께 본다.
     * 재분배 뒤 lease 보다 오래 기다린다. 재분배로 heartbeat 가 끊기면 그 사이 만료돼 회수된다.
     */
    @Test
    fun `running jobs are not repeated when their partitions move to another worker`() {
        val dag = workflow.startDag()
        val jobs = listOf(dag.a, dag.b)
        val running = CountDownLatch(2)
        val finish = CountDownLatch(1)
        val first = RecordingHandler { _, _ -> running.countDown(); finish.await() }
        val second = RecordingHandler()
        val lease = arrayOf("--foundry.worker.lease-ttl=5s", "--foundry.worker.heartbeat-interval=500ms")
        startRole(env, "worker", "--foundry.worker.slots=2", *lease, handler = first).use { old ->
            startRole(env, "orchestrator", *FAST).use {
                assertTrue(running.await(30, TimeUnit.SECONDS))
                startRole(env, "worker", handler = second).use { new ->
                    eventually { listOf(old, new).all { it.partitions().size == 1 } }
                    assertEquals(setOf(0, 1), (old.partitions() + new.partitions()).toSet())
                    assertEquals(listOf(1L, 1L), env.committed(ROLE))
                    val leases = jobs.map { checkNotNull(workflow.leaseUntil(it)) }
                    eventually { workflow.now() > leases.max() }
                    assertEquals(setOf("RUNNING"), jobs.map(workflow::status).toSet())
                    finish.countDown()
                    // 후속 작업까지 새로 나뉜 파티션에서 한 번 실행된다
                    eventually { workflow.status(dag.next) == "SUCCEEDED" }
                    eventually { workflow.inbox("orchestrator-v1").size == 3 }
                }
            }
        }
        assertEquals(jobs.map { "${it.id}" }.sorted(), (first.received + second.received).ids() - "${dag.next.id}")
        (jobs + dag.next).forEach {
            assertEquals(listOf("SUCCEEDED"), workflow.outcomes(it))
            assertEquals(listOf("DISCOVERY_RUN_REQUESTED", "JOB_SUCCEEDED"), workflow.outbox(it))
        }
        assertEquals(3L, env.committed(ROLE).sum())
        assertEquals((jobs + dag.next).associate { workflow.eventId(it) to "ACCEPTED" }, workflow.inbox())
    }

    /** lease 가 만료되면 복구가 새 명령을 내고 다음 worker 가 두 번째 시도로 끝낸다. */
    private fun assertFinishedByNext(job: Job) {
        workflow.expireLease(job)
        val handler = RecordingHandler()
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", handler = handler).use { eventually { workflow.inbox("orchestrator-v1").isNotEmpty() } }
        }
        val received = handler.received.single()
        assertEquals(listOf(2, 2), listOf(received.generation, received.attempt))
        assertEquals("SUCCEEDED", workflow.status(job))
        assertEquals(listOf("LEASE_EXPIRED", "SUCCEEDED"), workflow.outcomes(job))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED", "DISCOVERY_RUN_REQUESTED", "JOB_SUCCEEDED"), workflow.outbox(job))
        assertEquals(List(2) { workflow.eventId(job, it + 1) }.associateWith { "ACCEPTED" }, workflow.inbox())
    }

    private fun List<AcceptedJob>.ids() = map { "${it.id}" }.sorted()

    private companion object {
        val FAST = arrayOf("--foundry.relay.poll-interval=100ms", "--foundry.recovery.poll-interval=100ms")
    }
}
