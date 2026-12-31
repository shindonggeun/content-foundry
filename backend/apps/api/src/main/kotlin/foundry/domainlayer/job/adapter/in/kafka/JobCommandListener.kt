package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.application.service.ExecutionSlots
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.logging.withLogContext
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.springframework.kafka.listener.AcknowledgingMessageListener
import org.springframework.kafka.support.Acknowledgment
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.RejectedExecutionException

/** 자리가 없으면 구독이 멈춰 있어 정상 경로에서는 생기지 않는다. offset 을 그대로 두고 다시 받는다. */
class NoExecutionSlotException : RuntimeException("실행 자리가 없는데 명령을 받았습니다")

/**
 * 자리를 잡고 명령을 수락한 뒤 실행을 시작한다. 수락과 ACK 의 예외는 컨테이너로 던져 offset 을 그대로 둔다.
 * 봉투에 결함이 있는 레코드는 자리를 잡지 않고 [deadLetter] 로 넘긴다.
 *
 * @param accept 돌아오기 전에 커밋한다
 * @param start 바로 돌아온다. 실행이 끝나면 자리를 반납한다
 */
class JobCommandListener(
    val type: JobType,
    private val json: JsonMapper,
    val slots: ExecutionSlots,
    private val deadLetter: DeadLetter,
    private val accept: (JobCommand) -> AcceptResult,
    private val start: (AcceptedJob, ExecutionSlots.Slot) -> Unit,
) : AcknowledgingMessageListener<String, String> {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun onMessage(record: ConsumerRecord<String, String>, acknowledgment: Acknowledgment?) {
        val command = record.readOrDeadLetter(acknowledgment, type.consumerRole, deadLetter, log) {
            json.readJobCommand(it, type)
        } ?: return
        withLogContext(command.traceId, command.jobId, command.contentId) {
            // ACK 한 명령에는 반드시 자리가 있어야 하므로 수락보다 먼저 잡는다
            val slot = slots.tryReserve() ?: throw NoExecutionSlotException()
            var started = false
            try {
                val result = accept(command)
                // 여기서 예외가 나면 실행하지 않는다. 다시 받은 명령은 Duplicate 가 되고 작업은 lease 만료로 복구한다
                checkNotNull(acknowledgment).acknowledge()
                when (result) {
                    is AcceptResult.Accepted -> started = start(command, result.job, slot)
                    is AcceptResult.Ignored -> log.warn("명령을 무시했습니다 {} {}", result.reason, command)
                    AcceptResult.Held -> log.info("정지한 채널이라 재개할 때까지 보류했습니다 {}", command)
                    AcceptResult.Duplicate -> log.info("이미 처리한 명령입니다 {}", command)
                }
            } finally {
                if (!started) slot.release()
            }
        }
    }

    /** 이미 확정한 명령이라 던지지 않는다. 던지면 같은 레코드를 다시 받아 Duplicate 로 끝난다. */
    private fun start(command: JobCommand, job: AcceptedJob, slot: ExecutionSlots.Slot): Boolean = try {
        start(job, slot)
        true
    } catch (_: RejectedExecutionException) {
        log.error("종료 중이라 실행하지 못했습니다. RUNNING 으로 남습니다 {}", command)
        false
    }
}

/** [type] 의 토픽에서 읽은 봉투. */
internal fun JsonMapper.readJobCommand(value: String?, type: JobType): JobCommand {
    val envelope = EnvelopeReader(this, value)
    if (envelope.eventType != type.requestedEvent) throw RejectedEnvelopeException("eventType")
    return JobCommand(
        eventId = envelope.eventId,
        traceId = envelope.traceId,
        channelId = envelope.channelId,
        subjectVersion = envelope.int("subjectVersion", 0),
        jobId = envelope.uuid("jobId"),
        generation = envelope.int("dispatchGeneration", 1),
        type = type,
        contentId = envelope.contentId,
        occurredAt = envelope.instantOrNull("occurredAt"),
    )
}
