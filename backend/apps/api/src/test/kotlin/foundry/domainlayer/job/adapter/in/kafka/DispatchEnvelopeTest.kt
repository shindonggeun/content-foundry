package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.application.service.WorkflowEvent
import foundry.domainlayer.job.domain.model.EventEnvelope
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobTopic
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.WorkflowEvents
import foundry.global.hash.stableHash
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

    /** 배포하는 동안 이전 버전과 함께 돌므로, 채널이 대상인 작업의 명령과 업무 키는 한 글자도 바뀌지 않는다. */
    @Test
    fun `a job on a channel keeps its envelope and its business key`() {
        val job = job(JobType.DISCOVERY_RUN)
        val requested = EventEnvelope.requested(job, Instant.parse("2026-12-25T04:05:06Z"))
        val expected = """{"eventId":"${requested.eventId}","eventType":"DISCOVERY_RUN_REQUESTED",""" +
            """"occurredAt":"2026-12-25T04:05:06Z","traceId":"${job.traceId}","channelId":"${job.channelId}",""" +
            """"aggregateType":"CHANNEL","aggregateId":"${job.channelId}","subjectVersion":4,"jobId":"${job.id}",""" +
            """"dispatchGeneration":2,"topicId":null,"contentId":null,"revisionId":null,"causationId":null,""" +
            """"payload":{},"schemaVersion":1}"""
        assertEquals(Contracts.json.readTree(expected), Contracts.json.readTree(json.writeValueAsString(requested)))

        val input = mapOf("requestId" to "1", "a" to "2")
        val new = NewJob(job.id, job.channelId, job.type, input, "trace")
        assertEquals(input, new.input)
        assertEquals(stableHash("a", "2", "requestId", "1"), new.parameterHash)
    }

    /** 결과 이벤트의 key 는 aggregateId 라, 대상이 콘텐츠면 콘텐츠다. DB 에 남는 key 는 JobApprovalPostgresTest 가 본다. */
    @Test
    fun `a job on a revision names its content and its approval makes the business key`() {
        val revision = JobRevision(contentId = UUID.randomUUID(), UUID.randomUUID(), no = 4, approvalId = UUID.randomUUID())
        val job = job(JobType.DISCOVERY_RUN, JobStatus.SUCCEEDED).copy(revision = revision)
        listOf(EventEnvelope.requested(job, job.createdAt), EventEnvelope.result(job, causationId = null)).forEach {
            val envelope = Contracts.json.readTree(json.writeValueAsString(it))
            assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), envelope))
            val expected = mapOf(
                "aggregateType" to "CONTENT", "aggregateId" to "${revision.contentId}",
                "contentId" to "${revision.contentId}", "revisionId" to "${revision.id}",
                "channelId" to "${job.channelId}", "subjectVersion" to "4",
            )
            assertEquals(expected, expected.mapValues { (name, _) -> envelope[name].asString() })
        }

        fun new(revision: JobRevision?) = NewJob(job.id, job.channelId, job.type, mapOf("a" to "1"), "trace", revision)
        assertEquals(mapOf("a" to "1", "scriptApprovalId" to "${revision.approvalId}"), new(revision).input)
        val hashes = listOf(null, revision, revision.copy(approvalId = UUID.randomUUID())).map { new(it).parameterHash }
        assertEquals(hashes.size, hashes.toSet().size)
        assertEquals(new(revision).parameterHash, new(revision.copy()).parameterHash)
    }

    /** 결과 이벤트의 key 도 주제다. */
    @Test
    fun `a job on a topic names its topic and keeps the input as it is`() {
        val topic = JobTopic(UUID.randomUUID(), researchRevision = 4)
        val job = job(JobType.TOPIC_RESEARCH, JobStatus.SUCCEEDED).copy(topic = topic)
        listOf(EventEnvelope.requested(job, job.createdAt), EventEnvelope.result(job, causationId = null)).forEach {
            val envelope = Contracts.json.readTree(json.writeValueAsString(it))
            assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), envelope))
            val expected = mapOf(
                "aggregateType" to "TOPIC", "aggregateId" to "${topic.id}", "topicId" to "${topic.id}",
                "channelId" to "${job.channelId}", "subjectVersion" to "4",
            )
            assertEquals(expected, expected.mapValues { (name, _) -> envelope[name].asString() })
            assertTrue(envelope["contentId"].isNull && envelope["revisionId"].isNull)
        }

        val input = mapOf("requestId" to "1")
        assertEquals(input, NewJob(job.id, job.channelId, job.type, input, "trace", topic = topic).input)
        val revision = JobRevision(UUID.randomUUID(), UUID.randomUUID(), no = 1, approvalId = UUID.randomUUID())
        assertThrows(IllegalArgumentException::class.java) {
            NewJob(job.id, job.channelId, job.type, input, "trace", revision, topic)
        }
    }

    /** worker 는 명령을, orchestrator 는 결과를 같은 규칙으로 읽는다. */
    @Test
    fun `an event about a topic must name that topic`() {
        val topic = JobTopic(UUID.randomUUID(), researchRevision = 0)
        val job = job(JobType.TOPIC_RESEARCH).copy(topic = topic)
        val body = json.writeValueAsString(EventEnvelope.requested(job, job.createdAt))
        assertEquals(job.id, json.readJobCommand(body, JobType.TOPIC_RESEARCH).jobId)
        val result = EventEnvelope.result(job.copy(status = JobStatus.SUCCEEDED), causationId = null)
        assertEquals(result.eventId, json.readWorkflowEvent(json.writeValueAsString(result)).eventId)
        val broken = mapOf(
            body.replace("\"topicId\":\"${topic.id}\"", "\"topicId\":null") to "topicId",
            body.replace("\"topicId\":\"${topic.id}\"", "\"topicId\":\"${job.channelId}\"") to "aggregateId",
            body.replace("\"aggregateId\":\"${topic.id}\"", "\"aggregateId\":\"${job.channelId}\"") to "aggregateId",
        )
        broken.forEach { (value, field) ->
            val failure = assertThrows(RejectedEnvelopeException::class.java) { json.readJobCommand(value, JobType.TOPIC_RESEARCH) }
            assertEquals(field, failure.field)
        }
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
