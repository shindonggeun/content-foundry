package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.adapter.out.kafka.DeadLetterPublisher
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobJoin
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.Job
import foundry.support.KafkaEnv
import foundry.support.RecordingHandler
import foundry.support.TestConsumer
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.eventually
import foundry.support.startRole
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import tools.jackson.databind.json.JsonMapper

private const val TOPIC = "job.discovery.v1"
private const val ROLE = "discovery-v1"
private const val EVENTS = "workflow.events.v1"
private const val EVENT_ROLE = "orchestrator-v1"
private const val PRIVATE = "PRIVATE-BODY"

/** 봉투에 결함이 있는 레코드만 DLT 로 옮기고 소비를 이어 간다. P1-10 */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class DeadLetterKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val join: JobJoin,
    private val recovery: JobRecovery,
    private val json: JsonMapper,
) {
    @BeforeEach
    fun reset() = workflow.reset()

    @Test
    fun `broken commands move to the dead letter topic and the ones behind them run`(output: CapturedOutput) {
        val env = KafkaEnv(TOPIC, "$TOPIC.dlt")
        val (first, version, type, last) = List(4) { workflow.startRun() }
        val broken = listOf(
            """{"payload":"$PRIVATE""",
            workflow.envelope(version).changed("\"schemaVersion\": 1", "\"schemaVersion\": 2"),
            workflow.envelope(type).changed("DISCOVERY_RUN_REQUESTED", PRIVATE),
        )
        env.send(TOPIC, 0, listOf(workflow.envelope(first)) + broken + workflow.envelope(last))
        val handler = RecordingHandler()
        startRole(env, "worker", handler = handler).use {
            eventually { env.committed(ROLE) == listOf(5L, 0L) && workflow.status(last) == "SUCCEEDED" }
        }

        assertEquals(listOf(first, last).associate { workflow.eventId(it) to "ACCEPTED" }, workflow.inbox())
        assertEquals(listOf("READY", "READY"), listOf(version, type).map(workflow::status))
        val letters = env.records("$TOPIC.dlt")
        assertEquals(broken, letters.map { it.value() })
        assertEquals(List(3) { "key" }, letters.map { it.key() })
        val originals = env.records(TOPIC).subList(1, 4)
        val causes = listOf("ENVELOPE_INVALID" to "body", "UNSUPPORTED_VERSION" to "schemaVersion", "ENVELOPE_INVALID" to "eventType")
        assertEquals(originals.zip(causes) { original, cause -> headers(original, ROLE, cause) }, letters.map(::headers))
        assertErrors(output, env, "JobCommandListener", TOPIC, listOf(1 to "body", 2 to "schemaVersion", 3 to "eventType"))
    }

    /** 옮길 수 없는 크기로 막히면 다시 보내도 풀리지 않는다. 깨진 UTF-8 은 문자열로 읽으며 3배가 된다. */
    @Test
    fun `records too big for the dead letter topic leave only their position`(output: CapturedOutput) {
        val env = KafkaEnv("$TOPIC.dlt")
        env.create(TOPIC, configs = mapOf("max.message.bytes" to "2000000"))
        val (first, last) = List(2) { workflow.startRun() }
        val largest = 900 * 1024 - "key".length
        val broken = listOf(largest, largest + 1, 1_100_000).map { PRIVATE.padEnd(it, 'x').toByteArray() } +
            ByteArray(400_000) { 0xFF.toByte() }
        env.sendBytes(TOPIC, 0, listOf(workflow.envelope(first).toByteArray()) + broken + workflow.envelope(last).toByteArray())
        startRole(env, "worker", handler = RecordingHandler()).use {
            eventually { env.committed(ROLE) == listOf(6L, 0L) && workflow.status(last) == "SUCCEEDED" }
        }

        // key 가 없으면 파티션이 흩어진다
        val letters = env.records("$TOPIC.dlt").sortedBy { headers(it).getValue("dlt-original-offset").toInt() }
        assertEquals(listOf("key") + List(3) { null }, letters.map { it.key() })
        assertEquals(listOf(String(broken.first())) + List(3) { null }, letters.map { it.value() })
        val originals = env.records(TOPIC).subList(1, 5).map { headers(it, ROLE, "ENVELOPE_INVALID" to "body") }
        val omitted = originals.zip(broken) { headers, body ->
            headers + mapOf("dlt-body" to "OMITTED", "dlt-body-bytes" to "${body.size}")
        }
        assertEquals(originals.take(1) + omitted.drop(1), letters.map(::headers))
        assertErrors(output, env, "JobCommandListener", TOPIC, (1..4).map { it to "body" })
    }

    /** 확인하지 못한 레코드를 넘기면 어디에도 남지 않는다. */
    @Test
    fun `an unconfirmed dead letter keeps the offset and holds back the commands behind it`(output: CapturedOutput) {
        val env = KafkaEnv(TOPIC)
        // broker 가 받지 않고 거절한다
        env.create("$TOPIC.dlt", configs = mapOf("max.message.bytes" to "100"))
        val (first, last) = List(2) { workflow.startRun() }
        val broken = """{"payload":"${PRIVATE.repeat(20)}"""
        env.send(TOPIC, 0, listOf(workflow.envelope(first), broken, workflow.envelope(last)))
        startRole(env, "worker", handler = RecordingHandler()).use {
            eventually { output.all.split("다시 시도합니다 record=${env.settings.topic(TOPIC)}-0@1").size > 2 }
            assertEquals(listOf(1L, 0L), env.committed(ROLE))
            assertEquals("READY", workflow.status(last))
            assertEquals(emptyList<Any>(), env.records("$TOPIC.dlt"))
            assertTrue("DeadLetterNotConfirmedException" in output.all, "재시도 로그에 원인의 종류가 있다")

            env.configure("$TOPIC.dlt", "max.message.bytes", "1048588")
            eventually { env.committed(ROLE) == listOf(3L, 0L) }
        }
        assertEquals(listOf(broken), env.records("$TOPIC.dlt").map { it.value() })
        assertEquals(listOf(first, last).associate { workflow.eventId(it) to "ACCEPTED" }, workflow.inbox())
        assertErrors(output, env, "JobCommandListener", TOPIC, listOf(1 to "body"))
    }

    /** 결합은 옮긴 이벤트가 없어도 DB 상태로 복구한다. */
    @Test
    fun `broken results move to the dead letter topic and the waiting job still opens`(output: CapturedOutput) {
        val env = KafkaEnv(EVENTS, "$EVENTS.dlt")
        val dag = workflow.startDag()
        val a = finish(dag.a)
        val unread = listOf("""{"payload":"$PRIVATE""", a.changed("JOB_SUCCEEDED", PRIVATE))
        lateinit var lost: String
        val deadLetters = DeadLetterPublisher(env.settings)
        val consumer = TestConsumer(workflowEventContainer(env.settings, WorkflowEventListener(json, deadLetters::publish, join::handle)))
        try {
            consumer.container.start()
            env.send(EVENTS, 0, unread + a)
            eventually { env.committed(EVENT_ROLE) == listOf(3L, 0L) }
            // 결합은 이벤트가 아니라 DB 상태로 판정한다. 앞의 이벤트를 처리한 뒤에 끝나야 이 이벤트만 남는다
            lost = finish(dag.b).changed("\"jobId\": \"${dag.b.id}\"", "\"jobId\": null")
            env.send(EVENTS, 0, listOf(lost))
            eventually { env.committed(EVENT_ROLE) == listOf(4L, 0L) }
        } finally {
            consumer.container.stop()
            deadLetters.destroy()
        }

        assertEquals(mapOf(workflow.resultId(dag.a) to "ACCEPTED"), workflow.inbox(EVENT_ROLE))
        val letters = env.records("$EVENTS.dlt")
        assertEquals(unread + lost, letters.map { it.value() })
        val moved = listOf(0 to "body", 1 to "eventType", 3 to "jobId")
        val originals = env.records(EVENTS)
        assertEquals(
            moved.map { (offset, field) -> headers(originals[offset], EVENT_ROLE, "ENVELOPE_INVALID" to field) },
            letters.map(::headers),
        )
        assertErrors(output, env, "WorkflowEventListener", EVENTS, moved)

        assertEquals("WAITING_DEPENDENCY", workflow.status(dag.next))
        listOf(dag.a, dag.b).forEach { workflow.finishedAgo(it, minutes = 6) }
        assertEquals(listOf(dag.next.id), recovery.releaseWaiting().map { it.id })
        assertEquals("READY", workflow.status(dag.next))
        assertEquals(1, workflow.commands(dag.next).size)
    }

    private fun headers(original: ConsumerRecord<String, String>, role: String, cause: Pair<String, String>) = mapOf(
        "dlt-original-topic" to original.topic(),
        "dlt-original-partition" to "${original.partition()}",
        "dlt-original-offset" to "${original.offset()}",
        "dlt-original-timestamp" to "${original.timestamp()}",
        "dlt-consumer-role" to role,
        "dlt-reason" to cause.first,
        "dlt-field" to cause.second,
    )

    private fun headers(letter: ConsumerRecord<String, String>) = letter.headers().associate { it.key() to String(it.value()) }

    /** 옮긴 레코드마다 위치와 필드를 한 번 남긴다. 본문은 어느 로그에도 없다. */
    private fun assertErrors(output: CapturedOutput, env: KafkaEnv, logger: String, topic: String, moved: List<Pair<Int, String>>) {
        val errors = output.all.lines().filter { " ERROR " in it }
        assertEquals(moved.size, errors.size, errors.toString())
        errors.zip(moved).forEach { (error, record) ->
            assertTrue(logger in error, error)
            assertTrue("record=${env.settings.topic(topic)}-0@${record.first} field=${record.second}" in error, error)
        }
        assertFalse(PRIVATE in output.all)
    }

    private fun String.changed(from: String, to: String) = replace(from, to).also { assertFalse(it == this) }

    /** 수락하고 끝낸 뒤 relay 가 보낼 결과 이벤트를 돌려준다. */
    private fun finish(job: Job): String {
        val accepted = acceptance.accept(workflow.command(job)) as AcceptResult.Accepted
        check(completion.succeed(accepted.job))
        return workflow.envelope(workflow.resultId(job))
    }
}
