package foundry.domainlayer.notification.adapter.`in`.kafka

import foundry.domainlayer.notification.application.service.NotificationIntake
import foundry.domainlayer.notification.domain.model.IntakeIgnore
import foundry.domainlayer.notification.domain.model.NOTIFICATION_EVENT
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.global.logging.withLogContext
import foundry.global.metrics.recording
import io.micrometer.core.instrument.MeterRegistry
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.kafka.listener.AcknowledgingMessageListener
import org.springframework.kafka.support.Acknowledgment
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * 알림 요청을 받는다. 작업 명령과 달리 결함이 있는 레코드에서 멈추지 않고 넘긴다. 알림은 상태를 바꾸지 않고,
 * 멈추면 멈췄다고 알릴 수단이 사라진다(ADR-043). DB 오류는 컨테이너로 던져 offset 을 그대로 둔다.
 */
class NotificationListener(
    private val intake: NotificationIntake,
    private val json: JsonMapper,
    registry: MeterRegistry? = null,
) : AcknowledgingMessageListener<String, String> {
    private val log = LoggerFactory.getLogger(javaClass)

    private val counts = listOf("processed", "ignored", "skipped", "error").associateWith {
        registry?.counter("foundry.notification.records", "result", it)
    }

    override fun onMessage(record: ConsumerRecord<String, String>, acknowledgment: Acknowledgment?) {
        val result = try {
            consume(record)
        } catch (failure: Exception) {
            count("error")
            throw failure
        }
        count(result)
        checkNotNull(acknowledgment).acknowledge()
    }

    private fun count(result: String) {
        recording { counts[result]?.increment() }
    }

    private fun consume(record: ConsumerRecord<String, String>): String =
        when (val read = json.readNotificationRequest(record.value())) {
            NotificationRecord.Unreadable -> skipped(record, Level.WARN, "봉투를 읽을 수 없습니다")
            NotificationRecord.WithoutId -> skipped(record, Level.ERROR, "eventId 가 없습니다")
            NotificationRecord.OtherEvent -> "skipped"
            is NotificationRecord.Event -> withLogContext(read.traceId?.toString()) { accept(read) }
        }

    private fun accept(event: NotificationRecord.Event): String {
        val ignored = try {
            intake.acceptEvent(event.id, event.request, event.ignored)
        } catch (_: DataIntegrityViolationException) {
            // 예외 메시지에는 넣으려던 값이 들어간다. 다시 해도 같은 결과라 기록하고 넘긴다
            intake.recordRejected(event.id)
            IntakeIgnore.STORE_REJECTED
        } ?: run {
            // 저장 거절 시에는 본문의 대상 ID를 남기지 않는다.
            val subject = event.request
            withLogContext(
                traceId = null,
                jobId = subject?.takeIf { it.subjectType == SubjectType.JOB }?.subjectId,
                contentId = subject?.takeIf { it.subjectType == SubjectType.CONTENT }?.subjectId,
            ) { log.info("알림 요청을 처리했습니다 eventId={}", event.id) }
            return "processed"
        }
        // 생산자와 소비자의 배포가 어긋났거나 코드가 DB 의 규칙을 모른다
        val level = if (ignored in setOf(IntakeIgnore.UNKNOWN_KIND, IntakeIgnore.STORE_REJECTED)) Level.ERROR else Level.WARN
        log.atLevel(level).log("알림 요청을 무시했습니다 eventId={} reason={}", event.id, ignored)
        return "ignored"
    }

    private fun skipped(record: ConsumerRecord<String, String>, level: Level, message: String): String {
        log.atLevel(level)
            .log("알림 요청을 기록 없이 넘깁니다. {} record={}-{}@{}", message, record.topic(), record.partition(), record.offset())
        return "skipped"
    }
}

/** 토픽에서 읽은 레코드. */
internal sealed interface NotificationRecord {
    /** 봉투가 아니다. */
    data object Unreadable : NotificationRecord

    /** 처리했다고 기록할 ID 가 없다. */
    data object WithoutId : NotificationRecord

    data object OtherEvent : NotificationRecord

    /** [request] 와 [ignored] 중 하나만 있다. */
    class Event(val id: UUID, val request: NotificationRequest?, val ignored: IntakeIgnore?, val traceId: UUID? = null) : NotificationRecord
}

/** 판정에 쓰는 필드만 확인하고 모르는 필드는 무시한다. 거절하면 알림을 잃으므로 payload 도 닫힌 형식으로 보지 않는다. */
internal fun JsonMapper.readNotificationRequest(value: String?): NotificationRecord {
    val envelope = try {
        value?.let(::readTree)
    } catch (_: JacksonException) {
        null
    }
    return when (envelope?.text("eventType")) {
        null -> NotificationRecord.Unreadable
        NOTIFICATION_EVENT -> envelope.uuid("eventId")?.let { envelope.readEvent(it) } ?: NotificationRecord.WithoutId
        else -> NotificationRecord.OtherEvent
    }
}

private fun JsonNode.readEvent(eventId: UUID): NotificationRecord.Event {
    fun ignored(reason: IntakeIgnore) = NotificationRecord.Event(eventId, request = null, reason)

    if (path("schemaVersion").takeIf { it.isInt }?.asInt() != 1) return ignored(IntakeIgnore.UNSUPPORTED_VERSION)
    val channelId = uuid("channelId") ?: return ignored(IntakeIgnore.ENVELOPE_INVALID)
    val occurredAt = instant("occurredAt") ?: return ignored(IntakeIgnore.ENVELOPE_INVALID)

    val payload = path("payload")
    val kindName = payload.text("kind") ?: return ignored(IntakeIgnore.PAYLOAD_INVALID)
    val subject = payload.text("subjectType") ?: return ignored(IntakeIgnore.PAYLOAD_INVALID)
    val subjectId = payload.uuid("subjectId")
    // 형식이 틀린 subjectId 를 없는 값으로 넘기지 않는다
    val hasSubject = !payload.path("subjectId").run { isNull || isMissingNode }
    if (hasSubject != (subjectId != null) || hasSubject == (subject == SubjectType.NONE.name)) {
        return ignored(IntakeIgnore.PAYLOAD_INVALID)
    }

    val kind = NotificationKind.entries.find { it.name == kindName } ?: return ignored(IntakeIgnore.UNKNOWN_KIND)
    val subjectType = kind.subjects.find { it.name == subject } ?: return ignored(IntakeIgnore.PAYLOAD_INVALID)
    return NotificationRecord.Event(
        eventId, NotificationRequest(eventId, channelId, kind, subjectType, subjectId, occurredAt), ignored = null, traceId = uuid("traceId"),
    )
}

private val UUID_FORMAT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

private fun JsonNode.text(name: String): String? = path(name).takeIf { it.isString }?.asString()

private fun JsonNode.uuid(name: String): UUID? = text(name)?.takeIf(UUID_FORMAT::matches)?.let(UUID::fromString)

/** DB 가 담지 못하는 먼 시각도 형식 오류로 본다. */
private fun JsonNode.instant(name: String): Instant? = try {
    text(name)?.let(Instant::parse)?.takeIf { it in Instant.EPOCH..Instant.parse("9999-12-31T23:59:59Z") }
} catch (_: DateTimeParseException) {
    null
}
