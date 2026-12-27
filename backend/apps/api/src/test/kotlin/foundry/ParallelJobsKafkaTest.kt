package foundry

import foundry.adapter.kafka.JobCommandContainers
import foundry.application.job.AcceptedJob
import foundry.application.job.ExecutionSlots
import foundry.application.job.JobRunner
import foundry.support.Contracts
import foundry.support.KafkaEnv
import foundry.support.RecordingHandler
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.assertCommittedAreRecorded
import foundry.support.count
import foundry.support.eventually
import foundry.support.startRole
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ConfigurableApplicationContext
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val COMMANDS = "job.discovery.v1"
private const val EVENTS = "workflow.events.v1"

/** 앱이 만드는 구독, 실행기, relay, 결합을 한 JVM 의 여러 앱 컨텍스트로 띄워 잇는다. P1-01 */
@WorkflowTest
class ParallelJobsKafkaTest @Autowired constructor(private val workflow: Workflow) {
    private val env = KafkaEnv(COMMANDS, EVENTS)

    @BeforeEach
    fun reset() = workflow.reset()

    /** P1-01 */
    @ParameterizedTest
    @ValueSource(strings = ["a", "b"])
    fun `siblings overlap on two workers and the next job runs once whichever ends last`(last: String) {
        val started = CountDownLatch(2)
        val finish = mapOf("a" to CountDownLatch(1), "b" to CountDownLatch(1))
        lateinit var names: Map<UUID, String>
        val handlers = List(2) {
            RecordingHandler { job, _ ->
                val latch = finish[names[job.id]] ?: return@RecordingHandler
                started.countDown()
                check(started.await(30, TimeUnit.SECONDS)) { "다른 형제와 겹치지 않았다" }
                latch.await()
            }
        }
        startRole(env, "worker", handler = handlers[0]).use { first ->
            startRole(env, "worker", handler = handlers[1]).use { second ->
                eventually { listOf(first, second).all { it.partitions().size == 1 } }
                val dag = workflow.startDag()
                names = mapOf(dag.a.id to "a", dag.b.id to "b", dag.next.id to "next")
                val (late, early) = listOf(dag.a, dag.b).let { if (last == "a") it else it.reversed() }
                startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms").use {
                    assertTrue(started.await(30, TimeUnit.SECONDS))
                    finish.getValue(names.getValue(early.id)).countDown()
                    eventually { workflow.status(early) == "SUCCEEDED" }
                    eventually { workflow.inbox("orchestrator-v1").keys == setOf(workflow.resultId(early)) }
                    assertEquals("WAITING_DEPENDENCY", workflow.status(dag.next))

                    finish.getValue(names.getValue(late.id)).countDown()
                    // 후속 작업의 결과까지 처리한 뒤에 센다
                    eventually { workflow.inbox("orchestrator-v1").size == 3 }
                }
                assertEquals("SUCCEEDED", workflow.status(dag.next))
                assertEquals(listOf("DISCOVERY_RUN_REQUESTED", "JOB_SUCCEEDED"), workflow.outbox(dag.next))
                assertEquals(1, workflow.attempts(dag.next))
                val commands = env.records(COMMANDS).map { Contracts.json.readTree(it.value())["jobId"].asString() }
                assertEquals(listOf(dag.a, dag.b, dag.next).map { "${it.id}" }.sorted(), commands.sorted())
                assertEquals(
                    1,
                    workflow.jdbc.count(
                        """
                        job_attempts a JOIN job_attempts b ON a.started_at < b.ended_at AND b.started_at < a.ended_at
                        WHERE a.job_id = ? AND b.job_id = ?
                        """,
                        dag.a.id, dag.b.id,
                    ),
                    "두 시도의 시간이 겹친다",
                )
                // 각 worker 는 자기 파티션의 형제만 실행했다. a 의 명령은 파티션 0, b 는 1 에 있다
                val ran = handlers.map { handler -> handler.received.map { names.getValue(it.id) } }
                listOf(first, second).zip(ran).forEach { (worker, jobs) ->
                    assertEquals(listOf(listOf("a", "b")[worker.partitions().single()]), jobs - "next")
                }
                assertEquals(1, ran.flatten().count { it == "next" })
            }
        }
        assertCommittedAreRecorded(env, COMMANDS, "discovery-v1", workflow)
        assertCommittedAreRecorded(env, EVENTS, "orchestrator-v1", workflow)
    }

    /** 구독을 먼저 멈추고 실행 중인 작업을 기다린다. */
    @Test
    fun `a stopping worker finishes the job it is running`() {
        val dag = workflow.startDag()
        val running = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val handler = RecordingHandler { _, _ -> running.countDown(); finish.await() }
        env.send(COMMANDS, 0, listOf(dag.a, dag.b).map(workflow::envelope))
        val worker = startRole(env, "worker", handler = handler)
        assertTrue(running.await(30, TimeUnit.SECONDS))
        val containers = worker.getBean(JobCommandContainers::class.java)
        val runner = worker.getBean(JobRunner::class.java)
        // 없는 작업이라 시작 heartbeat 가 거절되고 아무것도 하지 않는다
        val unknown = AcceptedJob(
            UUID.randomUUID(), dag.a.channelId, dag.a.type, 1, 1, UUID.randomUUID(), "trace", emptyMap(), UUID.randomUUID(),
        )
        val slot = checkNotNull(ExecutionSlots(1).tryReserve())
        val closing = thread { worker.close() }
        eventually { runCatching { runner.start(unknown, handler, slot) }.exceptionOrNull() is RejectedExecutionException }
        assertFalse(containers.isRunning, "실행기가 닫히기 시작했으면 구독은 이미 멈췄다")
        assertEquals("RUNNING", workflow.status(dag.a))
        finish.countDown()
        closing.join(TimeUnit.SECONDS.toMillis(30))
        assertEquals("SUCCEEDED", workflow.status(dag.a), "DB 연결은 실행기보다 늦게 닫힌다")
        assertEquals("READY", workflow.status(dag.b), "자리가 비어도 멈춘 구독은 다시 받지 않는다")
    }

    private fun ConfigurableApplicationContext.partitions(): List<Int> =
        getBean(JobCommandContainers::class.java).containers.flatMap { it.assignedPartitions.orEmpty() }.map { it.partition() }
}
