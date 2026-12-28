package foundry

import foundry.adapter.kafka.RejectedEnvelopeException
import foundry.adapter.kafka.readWorkflowEvent
import foundry.application.job.EventEnvelope
import foundry.application.job.Job
import foundry.application.job.JobStatus
import foundry.application.job.JobType
import foundry.application.job.WorkflowEvent
import foundry.application.job.WorkflowEvents
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.readTopicManifest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/** 실행 명령과 결과 이벤트의 봉투가 `contracts/` 의 스키마를 따른다. outbox 가 쓰는 앱의 JsonMapper 로 확인한다. */
@ApiServerTest
class DispatchEnvelopeTest @Autowired constructor(private val json: JsonMapper) {
    private val schema = Contracts.read("kafka/event-envelope-v1.schema.json")

    @ParameterizedTest
    @EnumSource(JobType::class)
    fun `command of every job type matches the schema`(type: JobType) {
        val job = job(type)
        val requested = EventEnvelope.requested(job, Instant.parse("2026-12-25T04:05:06Z"))
        val envelope = Contracts.json.readTree(json.writeValueAsString(requested))
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), envelope))
        // 스키마는 모르는 키를 허용하므로 키 목록을 따로 비교한다
        assertEquals(schema["required"].values().map { it.asString() }.toSet(), envelope.propertyNames().toSet())

        val expected = mapOf(
            "eventType" to type.requestedEvent,
            "occurredAt" to "2026-12-25T04:05:06Z",
            "traceId" to job.traceId,
            "channelId" to job.channelId.toString(),
            "aggregateId" to job.channelId.toString(),
            "jobId" to job.id.toString(),
        )
        assertEquals(expected, expected.mapValues { (name, _) -> envelope[name].asString() })
        assertEquals(listOf(4, 2), listOf(envelope["subjectVersion"].asInt(), envelope["dispatchGeneration"].asInt()))
    }

    @ParameterizedTest
    @EnumSource(JobType::class)
    fun `result of every job type matches the schema`(type: JobType) {
        val job = job(type, JobStatus.SUCCEEDED, updatedAt = Instant.parse("2026-12-25T04:05:06.123456Z"))
        val causationId = UUID.randomUUID()
        val succeeded = EventEnvelope.result(job, causationId)
        val envelope = Contracts.json.readTree(json.writeValueAsString(succeeded))
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), envelope))
        assertEquals(schema["required"].values().map { it.asString() }.toSet(), envelope.propertyNames().toSet())

        val expected = mapOf(
            "eventType" to "JOB_SUCCEEDED",
            "occurredAt" to "2026-12-25T04:05:06.123456Z",
            "traceId" to job.traceId,
            "aggregateType" to "CHANNEL",
            "aggregateId" to job.channelId.toString(),
            "jobId" to job.id.toString(),
            "causationId" to "$causationId",
        )
        assertEquals(expected, expected.mapValues { (name, _) -> envelope[name].asString() })
        assertEquals(listOf(4, 2), listOf(envelope["subjectVersion"].asInt(), envelope["dispatchGeneration"].asInt()))
        // orchestrator 가 읽는 값과 같다
        val event = WorkflowEvent(succeeded.eventId, "JOB_SUCCEEDED", job.traceId, job.channelId, job.id)
        assertEquals(event, json.readWorkflowEvent("$envelope"))
    }

    /** lease 회수가 끝낸 작업은 원인이 된 이벤트가 없다. */
    @Test
    fun `result of a failed job matches the schema and must name the job`() {
        val job = job(JobType.DISCOVERY_RUN, JobStatus.FAILED)
        val failed = EventEnvelope.result(job, causationId = null)
        val body = json.writeValueAsString(failed)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), Contracts.json.readTree(body)))
        val event = WorkflowEvent(failed.eventId, "JOB_FAILED", job.traceId, job.channelId, job.id)
        assertEquals(event, json.readWorkflowEvent(body))
        val unnamed = body.replace("\"jobId\":\"${job.id}\"", "\"jobId\":null")
        assertEquals("jobId", assertThrows(RejectedEnvelopeException::class.java) { json.readWorkflowEvent(unnamed) }.field)
    }

    @ParameterizedTest
    @EnumSource(JobStatus::class, names = ["SUCCEEDED", "FAILED"], mode = EnumSource.Mode.EXCLUDE)
    fun `a job that has not ended has no result`(status: JobStatus) {
        assertThrows(IllegalStateException::class.java) { EventEnvelope.result(job(JobType.DISCOVERY_RUN, status), null) }
    }

    /** 형식은 스키마, 길이는 `outbox_events.event_type` 과 같다. */
    @Test
    fun `an event type outside the contract is rejected by name`() {
        val succeeded = EventEnvelope.result(job(JobType.DISCOVERY_RUN, JobStatus.SUCCEEDED), UUID.randomUUID())
        fun read(type: String) =
            json.readWorkflowEvent(json.writeValueAsString(succeeded).replace("\"JOB_SUCCEEDED\"", "\"$type\"")).eventType
        listOf("JOB_ARCHIVED", "A".repeat(64)).forEach { assertEquals(it, read(it)) }
        listOf("", "A", "job_succeeded", "_JOB", "JOB SUCCEEDED", "JOB\\nFAKE", "A".repeat(65)).forEach {
            assertEquals("eventType", assertThrows(RejectedEnvelopeException::class.java) { read(it) }.field, it)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["2026-12-25T01:02:00Z", "2026-12-25T01:02:03.100Z", "2026-12-25T01:02:03.123456Z"])
    fun `time keeps the contract format`(time: String) {
        val envelope = EventEnvelope.requested(job(JobType.DISCOVERY_RUN), Instant.parse(time))
        val tree = Contracts.json.readTree(json.writeValueAsString(envelope))
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), tree))
        assertEquals(Instant.parse(time), Instant.parse(tree["occurredAt"].asString()))
    }

    @Test
    fun `every job type has a topic and a consumer role of its own`() {
        val topics = readTopicManifest().keys
        JobType.entries.forEach { type ->
            assertTrue(type.topicSuffix in topics, type.topicSuffix)
            // inbox_events_role_format 과 같다
            assertTrue(Regex("[a-z][a-z0-9-]*-v[0-9]+").matches(type.consumerRole), type.consumerRole)
        }
        assertEquals(JobType.entries.size, JobType.entries.map { it.consumerRole }.toSet().size)
        assertTrue(WorkflowEvents.TOPIC_SUFFIX in topics)
    }

    private fun job(
        type: JobType,
        status: JobStatus = JobStatus.READY,
        createdAt: Instant = Instant.parse("2026-12-25T01:02:03Z"),
        updatedAt: Instant = createdAt,
    ) = Job(
        id = UUID.randomUUID(),
        channelId = UUID.randomUUID(),
        subjectVersion = 4,
        type = type,
        status = status,
        dispatchGeneration = 2,
        nextRunAt = createdAt,
        lastErrorCode = null,
        traceId = UUID.randomUUID().toString(),
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
