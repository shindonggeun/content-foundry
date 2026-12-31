package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.adapter.`in`.kafka.readWorkflowEvent
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.support.Contracts
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.concurrently
import foundry.support.count
import foundry.support.eventually
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val ROLE = "orchestrator-v1"

/** 결과 이벤트로 기다리던 작업을 여는 트랜잭션. P1-01 의 유일성 */
@WorkflowTest
class JobJoinPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val join: JobJoin,
    private val json: JsonMapper,
) {
    @BeforeEach
    fun reset() = workflow.reset()

    @Test
    fun `the waiting job opens when its last dependency succeeds`() {
        val dag = workflow.startDag()
        val first = finish(dag.b)
        val before = workflow.jobRow(dag.next)
        assertEquals(JoinResult.Released(emptyList()), join.handle(first))
        assertEquals(before, workflow.jobRow(dag.next))
        assertEquals(emptyList<String>(), workflow.outbox(dag.next))

        val last = finish(dag.a)
        assertEquals(JoinResult.Released(listOf(dag.next.id)), join.handle(last))
        assertEquals("READY", workflow.status(dag.next))
        assertEquals(mapOf(first.eventId to "ACCEPTED", last.eventId to "ACCEPTED"), workflow.inbox(ROLE))

        val command = Contracts.json.readTree(workflow.envelope(dag.next))
        assertEquals("${last.eventId}", command["causationId"].asString())
        val opened = OffsetDateTime.parse(workflow.jobRow(dag.next)["updated_at"].asString())
        assertEquals(opened.toInstant(), OffsetDateTime.parse(command["occurredAt"].asString()).toInstant())
        assertEquals("trace-${dag.next.id}", command["traceId"].asString(), "열린 작업의 traceId 를 쓴다")
        assertEquals(AcceptResult.Accepted::class, acceptance.accept(workflow.command(dag.next))::class)
    }

    /** 두 형제의 이벤트는 후속 작업의 잠금을, 그 중복은 먼저 온 이벤트가 넣은 inbox 키를 기다린다. */
    @Test
    fun `events handled at once open the waiting job once`() {
        val dag = workflow.startDag()
        val events = listOf(finish(dag.a), finish(dag.b))
        val results = Executors.newFixedThreadPool(4).use { pool ->
            workflow.whileLocked(dag.next.id) { holder ->
                List(4) { index -> pool.submit(Callable { join.handle(events[index % 2]) }) }
                    .also { workflow.awaitBlocked(holder, 4) }
            }.map { it.get(10, TimeUnit.SECONDS) }
        }
        assertEquals(2, results.count { it == JoinResult.Duplicate })
        assertEquals(listOf(dag.next.id), results.filterIsInstance<JoinResult.Released>().flatMap { it.jobIds })
        assertEquals("READY", workflow.status(dag.next))
        assertEquals(listOf("DISCOVERY_RUN_REQUESTED"), workflow.outbox(dag.next))
        assertEquals(events.associate { it.eventId to "ACCEPTED" }, workflow.inbox(ROLE))
    }

    /**
     * 함께 열리는 작업은 id 순으로 잠근다. 두 결합의 순서가 다르면 하나씩 잡고 서로를 기다린다.
     * 두 결합의 순서는 실행 계획에 달려 있어, 한쪽은 id 순으로 잠그는 연결로 대신한다.
     */
    @Test
    fun `jobs that open together are locked in one order`() {
        val dag = workflow.startDag(waiting = 2)
        val event = listOf(finish(dag.b), finish(dag.a)).last()
        val (second, first) = dag.waiting.map { it.id }
        val result = Executors.newSingleThreadExecutor().use { executor ->
            workflow.whileLocked(first) { holder ->
                executor.submit(Callable { join.handle(event) }).also {
                    workflow.awaitBlocked(holder, 1)
                    holder.createStatement().use { it.executeQuery("SELECT 1 FROM jobs WHERE id = '$second' FOR UPDATE") }
                }
            }.get(20, TimeUnit.SECONDS)
        }
        assertEquals(setOf(first, second), (result as JoinResult.Released).jobIds.toSet())
        assertEquals(List(2) { listOf("DISCOVERY_RUN_REQUESTED") }, dag.waiting.map(workflow::outbox))
    }

    /** 접수가 앞 작업을 본 뒤 커밋하기 전에 앞 작업이 끝난다. 완료가 접수를 기다리지 않으면 이벤트가 먼저 지나간다. */
    @Test
    fun `a dependency that finishes during intake still opens the job`() {
        val before = workflow.startRun()
        val running = acceptance.accept(workflow.command(before)) as AcceptResult.Accepted
        val (next, finishing) = workflow.insertAfter(before) {
            CompletableFuture.supplyAsync { completion.succeed(running.job) }
                .also { eventually { workflow.jdbc.count("pg_locks WHERE NOT granted") > 0 } }
        }
        assertEquals("WAITING_DEPENDENCY", workflow.status(next))
        assertTrue(finishing.get(10, TimeUnit.SECONDS))
        val event = json.readWorkflowEvent(workflow.envelope(workflow.resultId(before)))
        assertEquals(JoinResult.Released(listOf(next.id)), join.handle(event))
    }

    /** 새 종류를 접수한 API 보다 orchestrator 가 이전 버전일 수 있다. 던지면 결과 이벤트의 소비가 그 자리에서 멈춘다. */
    @Test
    fun `a waiting job of a type this version does not know is left for a newer one`() {
        val dag = workflow.startDag(waiting = 2)
        val (unknown, known) = dag.waiting
        workflow.change(unknown, "type = 'FUTURE_RUN'")
        val event = listOf(finish(dag.a), finish(dag.b)).last()
        assertEquals(JoinResult.Released(listOf(known.id)), join.handle(event))
        assertEquals("WAITING_DEPENDENCY", workflow.status(unknown))
        assertEquals(emptyList<String>(), workflow.outbox(unknown))
    }

    /** 이벤트는 신호일 뿐이고 판정은 DB 상태로 한다. */
    @Test
    fun `an event about a job that has not succeeded opens nothing`() {
        val dag = workflow.startDag()
        finish(dag.a)
        val claimed = WorkflowEvent(UUID.randomUUID(), "JOB_SUCCEEDED", "trace", dag.b.channelId, dag.b.id)
        assertEquals(JoinResult.Released(emptyList()), join.handle(claimed))
        // 다른 채널의 이름으로는 열리지 않는다
        val event = finish(dag.b)
        val foreign = event.copy(eventId = UUID.randomUUID(), channelId = UUID.randomUUID())
        assertEquals(JoinResult.Released(emptyList()), join.handle(foreign))
        assertEquals("WAITING_DEPENDENCY", workflow.status(dag.next))
        assertEquals(JoinResult.Released(listOf(dag.next.id)), join.handle(event))
    }

    /** 필요한 작업이 실패하면 기다리던 작업은 그대로 남고, 다시 실행해 성공하면 열린다. */
    @Test
    fun `a failed dependency keeps the job waiting until it succeeds`() {
        val dag = workflow.startDag()
        finish(dag.a)
        val running = acceptance.accept(workflow.command(dag.b)) as AcceptResult.Accepted
        assertNotNull(completion.fail(running.job, PermanentJobException("TEST_ERROR")))
        val failed = json.readWorkflowEvent(workflow.envelope(workflow.resultId(dag.b, "JOB_FAILED")))
        val before = workflow.jobRow(dag.next)
        assertEquals(JoinResult.Released(emptyList()), join.handle(failed))
        assertEquals(mapOf(failed.eventId to "ACCEPTED"), workflow.inbox(ROLE))
        assertEquals(before, workflow.jobRow(dag.next))

        workflow.change(dag.b, "status = 'SUCCEEDED'")
        val succeeded = failed.copy(eventId = UUID.randomUUID(), eventType = "JOB_SUCCEEDED")
        assertEquals(JoinResult.Released(listOf(dag.next.id)), join.handle(succeeded))
    }

    @Test
    fun `an unknown event is recorded and changes nothing`() {
        val dag = workflow.startDag()
        val event = listOf(finish(dag.a), finish(dag.b)).first().copy(eventType = "JOB_ARCHIVED", jobId = null)
        assertEquals(listOf(JoinResult.Ignored, JoinResult.Duplicate), List(2) { join.handle(event) })
        assertEquals(mapOf(event.eventId to "UNKNOWN_EVENT_TYPE"), workflow.inbox(ROLE))
        assertEquals("WAITING_DEPENDENCY", workflow.status(dag.next))
    }

    @Test
    fun `a join that fails halfway leaves nothing and can be repeated`() {
        val dag = workflow.startDag()
        val event = listOf(finish(dag.a), finish(dag.b)).last()
        workflow.jdbc.whileFailing("INSERT", "outbox_events", "NEW.job_id = '${dag.next.id}'") {
            assertThrows(Exception::class.java) { join.handle(event) }
        }
        assertEquals(emptyMap<UUID, String>(), workflow.inbox(ROLE))
        assertEquals("WAITING_DEPENDENCY", workflow.status(dag.next))
        assertEquals(JoinResult.Released(listOf(dag.next.id)), join.handle(event))
    }

    /** 결과 이벤트가 하나도 처리되지 않은 채 두 형제가 동시에 끝난다. */
    @Test
    fun `siblings that finish at once still open the waiting job`() {
        val dag = workflow.startDag()
        val events = concurrently(2) { finish(listOf(dag.a, dag.b)[it]) }
        val opened = events.map(join::handle).map { (it as JoinResult.Released).jobIds }
        assertEquals(listOf(listOf(dag.next.id), emptyList()), opened)
    }

    /** 수락하고 끝낸 뒤 orchestrator 가 받을 결과 이벤트를 돌려준다. */
    private fun finish(job: Job): WorkflowEvent {
        val accepted = acceptance.accept(workflow.command(job)) as AcceptResult.Accepted
        check(completion.succeed(accepted.job))
        return json.readWorkflowEvent(workflow.envelope(workflow.resultId(job)))
    }
}
