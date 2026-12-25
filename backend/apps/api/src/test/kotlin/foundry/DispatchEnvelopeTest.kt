package foundry

import foundry.application.job.EventEnvelope
import foundry.application.job.Job
import foundry.application.job.JobStatus
import foundry.application.job.JobType
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.readTopicManifest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/** 실행 명령의 봉투가 `contracts/` 의 스키마를 따른다. outbox 가 쓰는 앱의 JsonMapper 로 확인한다. */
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
    }

    private fun job(type: JobType, createdAt: Instant = Instant.parse("2026-12-25T01:02:03Z")) = Job(
        id = UUID.randomUUID(),
        channelId = UUID.randomUUID(),
        subjectVersion = 4,
        type = type,
        status = JobStatus.READY,
        dispatchGeneration = 2,
        nextRunAt = createdAt,
        lastErrorCode = null,
        traceId = UUID.randomUUID().toString(),
        createdAt = createdAt,
        updatedAt = createdAt,
    )
}
