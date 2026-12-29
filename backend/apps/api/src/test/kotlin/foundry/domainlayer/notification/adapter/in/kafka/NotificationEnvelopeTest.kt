package foundry.domainlayer.notification.adapter.`in`.kafka

import foundry.domainlayer.notification.application.service.notificationEnvelope
import foundry.domainlayer.notification.domain.model.IntakeIgnore
import foundry.domainlayer.notification.domain.model.NOTIFICATION_ROLE
import foundry.domainlayer.notification.domain.model.NOTIFICATION_TOPIC
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.readTopicManifest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/** P3-07: 알림 요청의 봉투를 만들고 읽는다. 앱의 JsonMapper 로 확인한다. */
@ApiServerTest
class NotificationEnvelopeTest @Autowired constructor(private val json: JsonMapper) {
    private val schema = Contracts.read("kafka/event-envelope-v1.schema.json")
    private val channelId = UUID.randomUUID()

    @ParameterizedTest
    @EnumSource(NotificationKind::class)
    fun `every kind survives the envelope`(kind: NotificationKind) = kind.subjects.forEach { subjectType ->
        val subjectId = UUID.randomUUID().takeIf { subjectType != SubjectType.NONE }
        val occurredAt = Instant.parse("2026-12-27T01:02:03.123456Z")
        val sent = NotificationRequest(UUID.randomUUID(), channelId, kind, subjectType, subjectId, occurredAt)
        val envelope = envelope(sent)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), envelope))
        assertEquals(schema["required"].values().map { it.asString() }.toSet(), envelope.propertyNames().toSet())
        // 작업 참조가 있으면 outbox 가 작업의 실행 이벤트로 본다
        assertTrue(listOf("jobId", "dispatchGeneration").all { envelope[it].isNull })
        val example = Contracts.read("fixtures/event-envelope-v1.valid.json")
            .single { it["eventType"] == envelope["eventType"] }
        assertEquals(example["payload"].propertyNames().toSet(), envelope["payload"].propertyNames().toSet())

        val read = read(envelope) as NotificationRecord.Event
        val request = checkNotNull(read.request)
        assertEquals(null, read.ignored)
        assertEquals(listOf(sent.eventId, sent.eventId, channelId), listOf(read.id, request.eventId, request.channelId))
        assertEquals(listOf(kind, subjectType, subjectId), listOf(request.kind, request.subjectType, request.subjectId))
        assertEquals(occurredAt, request.occurredAt)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "{", "null", "[]", "\"text\"", "{}", """{"eventType":1}"""])
    fun `what is not an envelope has no id to record`(value: String) {
        assertEquals(NotificationRecord.Unreadable, json.readNotificationRequest(value))
        assertEquals(NotificationRecord.Unreadable, json.readNotificationRequest(null))
    }

    @Test
    fun `other events and events without an id are told apart`() {
        assertEquals(NotificationRecord.OtherEvent, read(envelope().put("eventType", "RESEARCH_COMPLETED")))
        listOf("not-a-uuid", "00000000-0000-4000-8000-00000000000A").forEach {
            assertEquals(NotificationRecord.WithoutId, read(envelope().put("eventId", it)))
        }
        assertEquals(NotificationRecord.WithoutId, read(envelope().apply { remove("eventId") }))
    }

    /** 값은 JSON 이고, 비어 있으면 필드를 뺀다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "/schemaVersion|2|UNSUPPORTED_VERSION",
            "/schemaVersion|\"1\"|UNSUPPORTED_VERSION",
            "/schemaVersion||UNSUPPORTED_VERSION",
            "/channelId|null|ENVELOPE_INVALID",
            "/channelId|\"channel\"|ENVELOPE_INVALID",
            "/occurredAt|\"yesterday\"|ENVELOPE_INVALID",
            "/occurredAt|1766800000|ENVELOPE_INVALID",
            "/occurredAt|\"+1000000-01-01T00:00:00Z\"|ENVELOPE_INVALID",
            "/payload||PAYLOAD_INVALID",
            "/payload|[]|PAYLOAD_INVALID",
            "/payload/kind|null|PAYLOAD_INVALID",
            "/payload/kind|\"published\"|UNKNOWN_KIND",
            "/payload/kind|\"FUTURE_KIND\"|UNKNOWN_KIND",
            "/payload/subjectType|null|PAYLOAD_INVALID",
            "/payload/subjectType|\"JOB\"|PAYLOAD_INVALID",
            "/payload/subjectType|\"NONE\"|PAYLOAD_INVALID",
            "/payload/subjectType|\"RENDER\"|PAYLOAD_INVALID",
            "/payload/subjectId|null|PAYLOAD_INVALID",
            "/payload/subjectId|\"content\"|PAYLOAD_INVALID",
            "/payload/subjectId|1|PAYLOAD_INVALID",
        ],
    )
    fun `defects are recorded with a reason`(pointer: String, value: String?, reason: IntakeIgnore) {
        val envelope = envelope()
        val (parent, field) = pointer.substringBeforeLast('/') to pointer.substringAfterLast('/')
        val target = envelope.at(parent) as ObjectNode
        if (value == null) target.remove(field) else target.set(field, json.readTree(value))
        val read = read(envelope) as NotificationRecord.Event
        assertEquals(reason to null, read.ignored to read.request)
        assertEquals(envelope["eventId"].asString(), "${read.id}")
    }

    /** 새 생산자가 먼저 배포돼도 옛 소비자가 알림을 버리지 않는다. */
    @Test
    fun `unknown fields do not lose the notification`() {
        val envelope = envelope()
        (envelope["payload"] as ObjectNode).put("title", "새 필드")
        assertEquals(null, (read(envelope.put("future", 1)) as NotificationRecord.Event).ignored)
    }

    @Test
    fun `requests the database would reject cannot be built`() {
        fun build(channelId: UUID?, kind: NotificationKind, subjectType: SubjectType, subjectId: UUID?) =
            NotificationRequest(UUID.randomUUID(), channelId, kind, subjectType, subjectId, Instant.EPOCH)
        val id = UUID.randomUUID()
        build(null, NotificationKind.RELOGIN_REQUIRED, SubjectType.NONE, null)
        listOf(
            { build(null, NotificationKind.PUBLISHED, SubjectType.CONTENT, id) },
            { build(channelId, NotificationKind.PUBLISHED, SubjectType.JOB, id) },
            { build(channelId, NotificationKind.PUBLISHED, SubjectType.CONTENT, null) },
            { build(channelId, NotificationKind.QUOTA_OR_CREDIT, SubjectType.NONE, id) },
        ).forEach { assertThrows(IllegalArgumentException::class.java) { it() } }
    }

    @Test
    fun `topic is in the manifest and the role fits the inbox`() {
        assertTrue(NOTIFICATION_TOPIC in readTopicManifest().keys)
        // inbox_events_role_format 과 같다
        assertTrue(Regex("[a-z][a-z0-9-]*-v[0-9]+").matches(NOTIFICATION_ROLE))
    }

    private fun envelope(
        request: NotificationRequest = NotificationRequest(
            UUID.randomUUID(), channelId, NotificationKind.PUBLISHED, SubjectType.CONTENT, UUID.randomUUID(), Instant.now(),
        ),
    ) = json.readTree(json.writeValueAsString(notificationEnvelope(channelId, request, "trace"))) as ObjectNode

    private fun read(envelope: JsonNode) = json.readNotificationRequest(json.writeValueAsString(envelope))
}
