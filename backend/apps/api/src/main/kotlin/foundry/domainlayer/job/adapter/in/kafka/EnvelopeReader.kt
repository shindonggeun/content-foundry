package foundry.domainlayer.job.adapter.`in`.kafka

import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.Logger
import org.springframework.kafka.support.Acknowledgment
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.DateTimeException
import java.time.Instant
import java.util.UUID

/** 다시 읽어도 같은 결과인 봉투 결함. 메시지에는 [field] 이름만 적고 받은 값은 적지 않는다. */
class RejectedEnvelopeException(val field: String) : RuntimeException("이벤트의 봉투가 올바르지 않습니다: $field")

private val UUID_FORMAT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val TRACE_ID_FORMAT = Regex("[!-~]{1,128}")
private val EVENT_TYPE_FORMAT = Regex("[A-Z][A-Z0-9_]{1,63}")

/** 봉투에서 판정에 쓰는 필드만 확인하며 읽는다. 모르는 필드는 무시한다. */
internal class EnvelopeReader(json: JsonMapper, value: String?) {
    private val envelope: JsonNode = try {
        json.readTree(value ?: throw RejectedEnvelopeException("body"))
    } catch (_: JacksonException) {
        // 원인 예외의 메시지에는 본문 일부가 들어간다
        throw RejectedEnvelopeException("body")
    }

    init {
        if (int("schemaVersion", 1) != 1) throw RejectedEnvelopeException("schemaVersion")
    }

    val eventId = uuid("eventId")
    val eventType = text("eventType", EVENT_TYPE_FORMAT)
    val traceId = text("traceId", TRACE_ID_FORMAT)
    val channelId = uuid("channelId")

    val contentId: UUID?

    init {
        val aggregateId = uuid("aggregateId")
        val type = text("aggregateType")
        contentId = if (type == "CONTENT") uuid("contentId") else null
        val expected = when (type) {
            "CHANNEL" -> channelId
            "CONTENT" -> contentId
            "TOPIC" -> uuid("topicId")
            else -> aggregateId
        }
        if (aggregateId != expected) throw RejectedEnvelopeException("aggregateId")
    }

    fun text(name: String, format: Regex? = null): String = envelope.path(name)
        .takeIf { it.isString }?.asString()?.takeIf { format == null || format.matches(it) }
        ?: throw RejectedEnvelopeException(name)

    fun uuid(name: String): UUID = UUID.fromString(text(name, UUID_FORMAT))

    fun uuidOrNull(name: String): UUID? = if (envelope.path(name).isNull) null else uuid(name)

    fun int(name: String, min: Int): Int = envelope.path(name)
        .takeIf { it.isInt }?.asInt()?.takeIf { it >= min }
        ?: throw RejectedEnvelopeException(name)

    /** 판정에 쓰지 않는 시각. 틀려도 거절하지 않는다. */
    fun instantOrNull(name: String): Instant? = try {
        envelope.path(name).takeIf { it.isString }?.let { Instant.parse(it.asString()) }
    } catch (_: DateTimeException) {
        null
    }
}

/** 레코드와 받은 역할, 결함이 있는 필드. 돌아오면 broker 가 받은 것이다. */
typealias DeadLetter = (ConsumerRecord<String, String>, consumerRole: String, field: String) -> Unit

/**
 * 결함이 있으면 DLT 로 옮기고 offset 을 확정한 뒤 null 을 돌려준다. 다시 읽어도 같은 결과라 남겨 두면 뒤의 레코드까지 막는다.
 * [deadLetter] 가 던지면 offset 을 확정하지 않아 같은 레코드를 다시 받는다.
 */
internal fun <T : Any> ConsumerRecord<String, String>.readOrDeadLetter(
    acknowledgment: Acknowledgment?,
    consumerRole: String,
    deadLetter: DeadLetter,
    log: Logger,
    parse: (String?) -> T,
): T? = try {
    parse(value())
} catch (rejected: RejectedEnvelopeException) {
    deadLetter(this, consumerRole, rejected.field)
    checkNotNull(acknowledgment).acknowledge()
    log.error(
        "봉투 결함이 있는 레코드를 DLT 로 옮기고 넘겼습니다 record={}-{}@{} field={}",
        topic(), partition(), offset(), rejected.field,
    )
    null
}
