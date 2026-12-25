package foundry.adapter.kafka

import foundry.application.job.AcceptResult
import foundry.application.job.JobCommand
import foundry.application.job.JobExecutor
import foundry.application.job.JobType
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.kafka.listener.AcknowledgingMessageListener
import org.springframework.kafka.support.Acknowledgment
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** 다시 읽어도 같은 결과인 봉투 결함. 메시지에는 [field] 이름만 적고 받은 값은 적지 않는다. */
class RejectedCommandException(val field: String) : RuntimeException("실행 명령의 봉투가 올바르지 않습니다: $field")

/** 명령을 수락한다. [accept] 는 돌아오기 전에 커밋한다. 예외는 모두 컨테이너로 던져 offset 을 그대로 둔다. */
class JobCommandListener(
    private val executor: JobExecutor,
    private val json: JsonMapper,
    private val accept: (role: String, command: JobCommand) -> AcceptResult,
) : AcknowledgingMessageListener<String, String> {
    private val log = LoggerFactory.getLogger(javaClass)

    val type: JobType get() = executor.type

    override fun onMessage(record: ConsumerRecord<String, String>, acknowledgment: Acknowledgment?) {
        val command = try {
            json.readJobCommand(record.value(), type)
        } catch (rejected: RejectedCommandException) {
            log.error(
                "봉투 결함으로 구독을 멈춥니다. offset 은 그대로 둡니다 record={}-{}@{} field={}",
                record.topic(), record.partition(), record.offset(), rejected.field,
            )
            throw rejected
        }
        MDC.putCloseable("traceId", command.traceId).use {
            val result = accept(type.consumerRole, command)
            // 여기서 실패하면 실행하지 않는다. 다시 받은 명령은 Duplicate 가 되고 작업은 lease 만료로 복구한다
            checkNotNull(acknowledgment).acknowledge()
            when (result) {
                is AcceptResult.Accepted -> executor.submit(result.job)
                is AcceptResult.Ignored -> log.warn("명령을 무시했습니다 {} {}", result.reason, command)
                AcceptResult.Duplicate -> log.info("이미 처리한 명령입니다 {}", command)
            }
        }
    }
}

private val UUID_FORMAT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val TRACE_ID_FORMAT = Regex("[!-~]{1,128}")

/** [type] 의 토픽에서 읽은 봉투. 판정에 쓰는 필드만 확인하고 모르는 필드는 무시한다. */
internal fun JsonMapper.readJobCommand(value: String?, type: JobType): JobCommand {
    val envelope = try {
        readTree(value ?: throw RejectedCommandException("body"))
    } catch (_: JacksonException) {
        // 원인 예외의 메시지에는 본문 일부가 들어간다
        throw RejectedCommandException("body")
    }

    fun text(name: String, format: Regex? = null): String = envelope.path(name)
        .takeIf { it.isString }?.asString()?.takeIf { format == null || format.matches(it) }
        ?: throw RejectedCommandException(name)

    fun uuid(name: String): UUID = UUID.fromString(text(name, UUID_FORMAT))

    fun int(name: String, min: Int): Int = envelope.path(name)
        .takeIf { it.isInt }?.asInt()?.takeIf { it >= min }
        ?: throw RejectedCommandException(name)

    if (int("schemaVersion", 1) != 1) throw RejectedCommandException("schemaVersion")
    if (text("eventType") != type.requestedEvent) throw RejectedCommandException("eventType")
    val channelId = uuid("channelId")
    val aggregateId = uuid("aggregateId")
    if (text("aggregateType") == "CHANNEL" && aggregateId != channelId) throw RejectedCommandException("aggregateId")
    return JobCommand(
        eventId = uuid("eventId"),
        traceId = text("traceId", TRACE_ID_FORMAT),
        channelId = channelId,
        subjectVersion = int("subjectVersion", 0),
        jobId = uuid("jobId"),
        generation = int("dispatchGeneration", 1),
        type = type,
    )
}
