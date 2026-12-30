package foundry.domainlayer.job.adapter.`in`.kafka

import foundry.domainlayer.job.application.service.JoinResult
import foundry.domainlayer.job.application.service.WorkflowEvent
import foundry.domainlayer.job.domain.model.WorkflowEvents
import foundry.global.kafka.KafkaSettings
import foundry.global.logging.withLogContext
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.springframework.kafka.listener.AcknowledgingMessageListener
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.kafka.support.Acknowledgment
import tools.jackson.databind.json.JsonMapper

/**
 * 결과 이벤트로 기다리던 작업을 연다. [handle] 은 돌아오기 전에 커밋한다. 예외는 모두 컨테이너로 던져 offset 을 그대로 둔다.
 * 봉투에 결함이 있는 레코드는 [deadLetter] 로 넘긴다.
 */
class WorkflowEventListener(
    private val json: JsonMapper,
    private val deadLetter: DeadLetter,
    private val handle: (WorkflowEvent) -> JoinResult,
) : AcknowledgingMessageListener<String, String> {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun onMessage(record: ConsumerRecord<String, String>, acknowledgment: Acknowledgment?) {
        val event = record.readOrDeadLetter(
            acknowledgment, WorkflowEvents.CONSUMER_ROLE, deadLetter, log, json::readWorkflowEvent,
        ) ?: return
        withLogContext(event.traceId, event.jobId, event.contentId) {
            val result = handle(event)
            checkNotNull(acknowledgment).acknowledge()
            when (result) {
                is JoinResult.Released -> log.info("결과 이벤트를 처리했습니다 opened={} {}", result.jobIds, event)
                JoinResult.Ignored -> log.warn("모르는 이벤트를 넘깁니다 {}", event)
                JoinResult.Duplicate -> log.info("이미 처리한 이벤트입니다 {}", event)
            }
        }
    }
}

internal fun JsonMapper.readWorkflowEvent(value: String?): WorkflowEvent {
    val envelope = EnvelopeReader(this, value)
    val jobId = envelope.uuidOrNull("jobId")
    if (envelope.eventType in WorkflowEvents.JOB_RESULTS && jobId == null) throw RejectedEnvelopeException("jobId")
    return WorkflowEvent(envelope.eventId, envelope.eventType, envelope.traceId, envelope.channelId, jobId, envelope.contentId)
}

internal fun workflowEventContainer(
    kafka: KafkaSettings,
    listener: WorkflowEventListener,
): KafkaMessageListenerContainer<String, String> =
    listenerContainer(kafka, WorkflowEvents.TOPIC_SUFFIX, WorkflowEvents.CONSUMER_ROLE, listener)
