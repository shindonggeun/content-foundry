package foundry

import foundry.adapter.security.BcryptPasswordHasher
import foundry.support.KafkaEnv
import foundry.support.RecordingHandler
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.count
import foundry.support.eventually
import foundry.support.newChannel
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
import org.springframework.dao.DataAccessException
import java.util.UUID

/** P5-01. 요청 하나의 traceId 로 세 역할의 로그를 잇는다. */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class TraceLogKafkaTest @Autowired constructor(private val workflow: Workflow) {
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
        val handler = RecordingHandler { _, _ -> error("failed on purpose") }
        startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms").use {
            // 발행한 뒤에 띄워야 발행과 수락의 로그 순서가 정해진다
            eventually { workflow.jdbc.count("outbox_events WHERE job_id = ? AND status = 'SENT'", job) == 1 }
            startRole(env, "worker", handler = handler).use { eventually { " ERROR " in output.all && handler.received.size == 1 } }
        }

        val lines = output.all.lines().mapNotNull(LINE::matchEntire).filter { it.groupValues[2] == traceId }
        assertTrue(lines.all { it.groupValues[3] == "$job" }, lines.joinToString("\n") { it.value })
        assertEquals(
            listOf(
                "INFO JobService 작업을 접수했습니다",
                "INFO KafkaEventPublisher 이벤트를 발행했습니다",
                "INFO JobMetrics 명령을 수락했습니다",
                "INFO JobMetrics 작업을 시작합니다",
                "ERROR JobRunner 작업을 끝내지 못했습니다",
            ),
            // 처음 발행할 때 만드는 producer 의 로그와 자리 로그에도 같은 ID 가 붙는다
            lines.map { it.destructured }.filter { (_, _, _, logger) -> logger.startsWith("f") && "ExecutionSlots" !in logger }
                .map { (level, _, _, logger, message) ->
                    "$level ${logger.substringAfterLast('.')} ${message.substringBefore("니다")}니다"
                },
        )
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

    private fun traceId(job: UUID) =
        workflow.jdbc.sql("SELECT trace_id FROM jobs WHERE id = ?").param(job).query(String::class.java).single()

    private companion object {
        /** 수준, traceId, jobId, 줄인 로거 이름, 메시지. */
        val LINE = Regex("""\S+ +([A-Z]+) .*\[traceId=(\S*) jobId=(\S*) contentId=\S*] +(\S+) +: (.*)""")
    }
}
