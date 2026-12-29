package foundry

import foundry.adapter.kafka.DeadLetter
import foundry.adapter.kafka.JobCommandListener
import foundry.adapter.kafka.NoExecutionSlotException
import foundry.adapter.kafka.RejectedEnvelopeException
import foundry.adapter.kafka.readJobCommand
import foundry.application.job.AcceptResult
import foundry.application.job.AcceptedJob
import foundry.application.job.ExecutionSlots
import foundry.application.job.IgnoreReason
import foundry.application.job.JobCommand
import foundry.application.job.JobStatus
import foundry.application.job.JobType
import foundry.application.job.LockedJob
import foundry.application.job.decide
import foundry.support.Contracts
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.util.UUID
import java.util.concurrent.RejectedExecutionException

/** Docker 없이 보는 명령 처리 규칙: 봉투 읽기, 판정 순서, 자리와 커밋과 ACK 와 실행의 순서. */
class JobCommandListenerTest {
    private val channel = "00000000-0000-4000-8000-000000000001"
    private val envelope = """
        {"schemaVersion":1,"eventId":"00000000-0000-4000-8000-000000000101","eventType":"DISCOVERY_RUN_REQUESTED",
        "traceId":"trace-1","channelId":"$channel","aggregateType":"CHANNEL","aggregateId":"$channel",
        "subjectVersion":0,"jobId":"00000000-0000-4000-8000-000000000005","dispatchGeneration":1,"futureField":{}}
    """.trimIndent()
    private val command = JobCommand(
        eventId = UUID.fromString("00000000-0000-4000-8000-000000000101"),
        traceId = "trace-1",
        channelId = UUID.fromString(channel),
        subjectVersion = 0,
        jobId = UUID.fromString("00000000-0000-4000-8000-000000000005"),
        generation = 1,
        type = JobType.DISCOVERY_RUN,
    )
    private val row = LockedJob(
        command.channelId, command.type, subjectVersion = 0, JobStatus.READY, generation = 1, attempt = 0, maxAttempts = 3,
        due = true, lastErrorCode = null,
    )
    private val scriptJob = row.copy(revisionId = UUID.randomUUID(), scriptApprovalId = UUID.randomUUID())

    /** 채널이 대상인 작업은 승인을 묻지 않는다. */
    private val noApproval = { _: UUID, _: UUID -> error("승인을 물었다") }
    private val job = AcceptedJob(
        command.jobId, command.channelId, command.type, generation = 1, attempt = 1, maxAttempts = 3, UUID.randomUUID(),
        "trace-1", emptyMap(), command.eventId,
    )
    private val steps = mutableListOf<String>()

    /** 자리가 하나라 잡으면 reserve, 반납하면 release 가 남는다. */
    private val slots = ExecutionSlots(1).apply { attach({ steps += "reserve" }, { steps += "release" }) }

    @Test
    fun `only the fields used for the decision are read`() = assertEquals(command, read(envelope))

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """ schemaVersion     | "schemaVersion":1    | "schemaVersion":2 """,
            """ schemaVersion     | "schemaVersion":1    | "schemaVersion":"1" """,
            """ eventId           | "eventId":"0         | "eventId":"x """,
            """ eventType         | DISCOVERY_RUN_       | RESEARCH_RUN_ """,
            """ traceId           | "trace-1"            | "trace 1" """,
            """ channelId         | "channelId":"0       | "channelId":" """,
            """ aggregateType     | "CHANNEL"            | null """,
            """ aggregateId       | "aggregateId":"00    | "aggregateId":"10 """,
            """ subjectVersion    | "subjectVersion":0   | "subjectVersion":-1 """,
            """ jobId             | "jobId":             | "job": """,
            """ dispatchGeneration| "dispatchGeneration":1 | "dispatchGeneration":null """,
            """ dispatchGeneration| "dispatchGeneration":1 | "dispatchGeneration":0 """,
        ],
    )
    fun `a wrong field is rejected by name`(field: String, from: String, to: String) =
        assertRejected(field, envelope.replace(from, to))

    @Test
    fun `an envelope of a content names it as the aggregate`() {
        val content = "00000000-0000-4000-8000-000000000009"
        val named = envelope.replace(""""CHANNEL","aggregateId":"$channel"""", """"CONTENT","aggregateId":"$content","contentId":"$content"""")
        assertEquals(command, read(named))
        assertRejected("aggregateId", named.replace(""""aggregateId":"$content"""", """"aggregateId":"$channel""""))
        assertRejected("contentId", named.replace(""""contentId":"$content"""", """"contentId":null"""))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "[]", "\"text\""])
    fun `a body that is not an envelope is rejected`(body: String) = assertRejected("schemaVersion", body)

    /** 지표에만 쓰는 값이라 틀려도 구독을 멈추지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = ["\"yesterday\"", "\"\"", "1", "null", "{}", "\"+1000000001-01-01T00:00:00Z\""])
    fun `a wrong time of occurrence does not reject the command`(occurredAt: String) =
        assertEquals(command, read(envelope.replace("\"traceId\"", "\"occurredAt\":$occurredAt,\"traceId\"")))

    @Test
    fun `the time of occurrence is read`() {
        val read = read(envelope.replace("\"traceId\"", "\"occurredAt\":\"2026-12-28T01:02:03.5Z\",\"traceId\""))
        assertEquals(command.copy(occurredAt = Instant.parse("2026-12-28T01:02:03.5Z")), read)
    }

    @Test
    fun `a broken body is rejected without quoting it`() {
        assertRejected("body", null)
        assertRejected("body", envelope.dropLast(1))
        assertRejected("body", "$envelope PRIVATE")
    }

    /** 앞의 이유가 우선한다. */
    @ParameterizedTest
    @CsvSource(
        "STALE_GENERATION,   2, 0, CANCELLED, false",
        "GENERATION_AHEAD,   0, 3, READY,     false",
        "JOB_NOT_READY,      1, 3, RUNNING,   false",
        "APPROVAL_STALE,     1, 3, READY,     false",
        "ATTEMPTS_EXHAUSTED, 1, 3, READY,     true",
    )
    fun `the first reason that applies wins`(
        reason: IgnoreReason, generation: Int, attempt: Int, status: JobStatus, approved: Boolean,
    ) {
        val job = scriptJob.copy(generation = generation, attempt = attempt, status = status)
        fun decide(job: LockedJob?) = decide(command, job) { _, _ -> job?.scriptApprovalId.takeIf { approved } }
        assertEquals(reason, decide(job))
        assertEquals(IgnoreReason.ENVELOPE_MISMATCH, decide(job.copy(subjectVersion = 1)))
        assertEquals(IgnoreReason.ENVELOPE_MISMATCH, decide(job.copy(channelId = UUID.randomUUID())))
        assertEquals(IgnoreReason.JOB_NOT_FOUND, decide(null))
    }

    @Test
    fun `a job on a revision starts only while its own approval is the effective one`() {
        fun decide(effective: UUID?) = decide(command, scriptJob) { channelId, revisionId ->
            assertEquals(scriptJob.channelId to scriptJob.revisionId, channelId to revisionId)
            effective
        }
        assertEquals(null, decide(scriptJob.scriptApprovalId))
        listOf(null, UUID.randomUUID()).forEach { assertEquals(IgnoreReason.APPROVAL_STALE, decide(it)) }
    }

    @ParameterizedTest
    @EnumSource(JobStatus::class)
    fun `only a ready job starts`(status: JobStatus) =
        assertEquals(if (status == JobStatus.READY) null else IgnoreReason.JOB_NOT_READY, decide(command, row.copy(status = status), noApproval))

    @Test
    fun `a slot is held before the commit and the job starts after the ack`() {
        receive(AcceptResult.Accepted(job))
        assertEquals(listOf("reserve", "commit", "ack", "start"), steps, "실행이 끝날 때까지 자리를 갖고 있다")
    }

    @Test
    fun `a job whose offset was not acknowledged does not start`() {
        assertThrows(IllegalStateException::class.java) { receive(AcceptResult.Accepted(job)) { error("commit failed") } }
        assertEquals(listOf("reserve", "commit", "release"), steps)
    }

    /** 이미 확정한 명령이라 던지면 안 된다. */
    @Test
    fun `a job that cannot start gives its slot back`() {
        receive(AcceptResult.Accepted(job), start = { throw RejectedExecutionException() })
        assertEquals(listOf("reserve", "commit", "ack", "release"), steps)
    }

    @Test
    fun `a command without a slot is not accepted`() {
        slots.tryReserve()
        steps.clear()
        assertThrows(NoExecutionSlotException::class.java) { receive(AcceptResult.Accepted(job)) }
        assertEquals(emptyList<String>(), steps)
    }

    @Test
    fun `a broken envelope does not take a slot`() {
        val listener = listener { _ -> error("수락하면 안 된다") }
        listener.onMessage(record("{}")) { steps += "ack" }
        assertEquals(listOf("dead letter discovery-v1 schemaVersion", "ack"), steps)
    }

    /** P1-10. 옮기지 못했는데 확정하면 레코드를 잃는다. */
    @Test
    fun `a broken envelope that could not be moved is not acknowledged`() {
        val listener = listener(deadLetter = { _, _, _ -> error("broker down") }) { _ -> error("수락하면 안 된다") }
        val failure = assertThrows(IllegalStateException::class.java) { listener.onMessage(record("{}")) { steps += "ack" } }
        assertEquals("broker down", failure.message)
        assertEquals(emptyList<String>(), steps)
    }

    @Test
    fun `ignored and repeated commands are only acknowledged`() {
        listOf(AcceptResult.Ignored(IgnoreReason.STALE_GENERATION), AcceptResult.Duplicate).forEach {
            steps.clear()
            receive(it)
            assertEquals(listOf("reserve", "commit", "ack", "release"), steps)
        }
    }

    @Test
    fun `a failed commit is not acknowledged`() {
        val listener = listener { _ -> error("rolled back") }
        assertThrows(IllegalStateException::class.java) { listener.onMessage(record()) { steps += "ack" } }
        assertEquals(listOf("reserve", "release"), steps)
    }

    private fun receive(result: AcceptResult, start: () -> Unit = { steps += "start" }, ack: () -> Unit = { steps += "ack" }) =
        listener(start) { _ -> steps += "commit"; result }.onMessage(record(), ack)

    private fun listener(
        start: () -> Unit = {},
        deadLetter: DeadLetter = { _, role, field -> steps += "dead letter $role $field" },
        accept: (JobCommand) -> AcceptResult,
    ) = JobCommandListener(JobType.DISCOVERY_RUN, Contracts.json, slots, deadLetter, accept) { _, _ -> start() }

    private fun record(body: String = envelope) = ConsumerRecord("topic", 0, 0L, "key", body)

    private fun read(body: String?) = Contracts.json.readJobCommand(body, JobType.DISCOVERY_RUN)

    private fun assertRejected(field: String, body: String?) {
        val rejected = assertThrows(RejectedEnvelopeException::class.java) { read(body) }
        assertEquals(field, rejected.field)
        assertEquals(null, rejected.cause)
        assertFalse("PRIVATE" in rejected.message.orEmpty())
    }
}
