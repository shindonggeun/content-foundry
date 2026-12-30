package foundry

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.job.application.service.JobService
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.KafkaEnv
import foundry.support.RecordingHandler
import foundry.support.ReviewedScript
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.count
import foundry.support.eventually
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.startRole
import foundry.support.startRun
import foundry.support.startWorkflowApi
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ApplicationContext
import org.springframework.dao.DataAccessException
import java.util.UUID

/** P5-01. 요청 하나의 traceId 로 세 역할의 로그를 잇는다. */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class TraceLogKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val jobs: JobService,
    private val beans: ApplicationContext,
) {
    private val env = KafkaEnv("job.discovery.v1", "workflow.events.v1")
    private val admin = workflow.jdbc.addUser(BcryptPasswordHasher(), admin = true)

    @BeforeEach
    fun reset() = workflow.reset()

    @Test
    fun `a failed job is found from its request to its failure by one id`(output: CapturedOutput) {
        val job = startWorkflowApi { api ->
            val session = admin.openSession(api.apiPort)
            session.startRun(api.apiPort, newChannel(api.apiPort, session))
        }
        val traceId = traceId(job)
        val handler = RecordingHandler { running, _ ->
            if (running.attempt == 1) throw RetryableJobException("SOURCE_UNAVAILABLE") else throw PermanentJobException("INPUT_REJECTED")
        }
        startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms", "--foundry.recovery.poll-interval=100ms").use {
            // 발행한 뒤에 띄워야 발행과 수락의 로그 순서가 정해진다
            eventually { sent(job) == 1 }
            startRole(env, "worker", handler = handler).use {
                eventually { workflow.jdbc.count("jobs WHERE id = ? AND status = 'RETRY_WAIT'", job) == 1 }
                workflow.jdbc.sql("UPDATE jobs SET next_run_at = clock_timestamp() WHERE id = ?").param(job).update()
                eventually { "결과 이벤트를 처리했습니다" in output.all }
            }
        }

        val lines = output.all.lines().mapNotNull(LINE::matchEntire).filter { it.groupValues[2] == traceId }
        assertTrue(lines.all { it.groupValues[3] == "$job" }, lines.joinToString("\n") { it.value })
        // 처음 발행할 때 만드는 producer 의 로그와 자리 로그에도 같은 ID 가 붙는다
        val steps = lines.map { it.destructured }.filter { (_, _, _, logger) -> logger.startsWith("f") && "ExecutionSlots" !in logger }
            .map { (level, _, _, logger, message) -> "$level ${logger.substringAfterLast('.')} $message".replace("$job", "ID") }
        val published = "INFO KafkaEventPublisher 이벤트를 발행했습니다"
        val run = listOf(
            "INFO JobMetrics 명령을 수락했습니다", "INFO JobMetrics 작업을 시작합니다", "WARN JobRunner 작업이 예외로 끝났습니다",
            "INFO JobMetrics 작업의 실패를 적었습니다", "INFO JobRunner 작업의 결과를 적었습니다",
        )
        assertEquals(
            listOf("INFO JobService 작업을 접수했습니다", published) + run,
            steps.take(7).map { it.substringBefore("니다") + "니다" },
        )
        // 재시도 뒤의 발행은 다른 프로세스의 로그와 순서가 바뀔 수 있다
        assertEquals(3, steps.count { it.startsWith(published) }, "명령 둘과 결과 이벤트 하나")
        assertEquals(
            listOf("INFO JobRecoveryLoop 다시 시도할 작업을 처리했습니다") + run + "INFO WorkflowEventListener 결과 이벤트를 처리했습니다",
            steps.drop(7).filterNot { it.startsWith(published) }.map { it.substringBefore("니다") + "니다" },
        )
        assertEquals(listOf("RETRY_WAIT", "FAILED"), steps.filter { "실패를 적었습니다" in it }.map { it.substringAfter("status=") })
    }

    @Test
    fun `a revision job carries the same content id through relay worker and join`(output: CapturedOutput) {
        val script = ReviewedScript(beans, workflow.actor, workflow.channel)
        val revision = script.edit()
        val job = script.start(revision, script.decide(revision))
        val ids = "[traceId=${job.traceId} jobId=${job.id} contentId=${script.content}]"
        startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms").use {
            startRole(env, "worker", handler = RecordingHandler()).use {
                eventually { output.all.lines().any { ids in it && "결과 이벤트를 처리했습니다" in it } }
            }
        }
        val lines = output.all.lines().filter { ids in it }
        listOf("이벤트를 발행했습니다", "명령을 수락했습니다", "작업을 시작합니다", "작업의 결과를 적었습니다").forEach { step ->
            assertTrue(lines.any { step in it }, step)
        }
    }

    /** 다른 요청이 바꾼 작업도 접수한 요청의 traceId 로 찾는다. 바꾼 요청의 traceId 는 감사 기록에 있다. */
    @Test
    fun `a decision about a job is logged with the id of its first request`(output: CapturedOutput) {
        val job = workflow.startRun()
        val request = IdempotentRequest("cancelJob", randomKey(), stableHash("test"))
        val cancel = { jobs.cancel(workflow.actor, job.id, request, "other-request") { StoredResponse(200, "{}") } }
        workflow.jdbc.whileFailing("INSERT", "audit_log", "NEW.action = 'JOB_CANCELLED'") {
            assertThrows(DataAccessException::class.java) { cancel() }
        }
        assertTrue("사람이 작업을 바꿨습니다" !in output.all, "되돌아간 변경은 남기지 않는다")
        repeat(2) { cancel() }
        val lines = output.all.lines().filter { "사람이 작업을 바꿨습니다" in it }
        assertEquals(1, lines.size, "같은 요청을 다시 보내면 바꾸지 않는다")
        assertTrue("[traceId=${job.traceId} jobId=${job.id} " in lines.single(), lines.single())
        assertTrue("action=JOB_CANCELLED status=CANCELLED generation=1" in lines.single(), lines.single())
    }

    @Test
    fun `the join of a finished job has the same ids`(output: CapturedOutput) {
        val job = workflow.startRun().id
        startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms").use {
            startRole(env, "worker", handler = RecordingHandler()).use { eventually { "결과 이벤트를 처리했습니다" in output.all } }
        }
        val joined = output.all.lines().mapNotNull(LINE::matchEntire).single { "결과 이벤트를 처리했습니다" in it.value }
        assertEquals(traceId(job) to "$job", joined.groupValues[2] to joined.groupValues[3])
    }

    /** 접수하지 못한 요청을 접수했다고 남기면 없는 작업을 찾게 된다. */
    @Test
    fun `a rolled back request leaves no accepted log`(output: CapturedOutput) {
        // 작업과 outbox 를 쓴 뒤의 감사에서 실패해 모두 롤백된다
        workflow.jdbc.whileFailing("INSERT", "audit_log", "NEW.action = 'JOB_REQUESTED'") {
            assertThrows(DataAccessException::class.java) { workflow.startRun() }
        }
        assertTrue("작업을 접수했습니다" !in output.all)
        workflow.startRun()
        assertTrue("작업을 접수했습니다 type=DISCOVERY_RUN" in output.all)
    }

    private fun sent(job: UUID) = workflow.jdbc.count("outbox_events WHERE job_id = ? AND status = 'SENT'", job)

    private fun traceId(job: UUID) =
        workflow.jdbc.sql("SELECT trace_id FROM jobs WHERE id = ?").param(job).query(String::class.java).single()

    private companion object {
        /** 수준, traceId, jobId, 줄인 로거 이름, 메시지. */
        val LINE = Regex("""\S+ +([A-Z]+) .*\[traceId=(\S*) jobId=(\S*) contentId=\S*] +(\S+) +: (.*)""")
    }
}
