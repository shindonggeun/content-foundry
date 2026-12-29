package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.EventEnvelope
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.WorkflowEvents
import java.util.UUID

/** READY 가 된 [job] 의 실행 명령을 넣는다. */
internal fun OutboxStore.appendCommand(job: Job, causationId: UUID? = null) = append(
    job.type.topicSuffix, partitionKey = job.id.toString(), EventEnvelope.requested(job, job.updatedAt, causationId),
)

/** 끝난 [job] 의 결과를 orchestrator 에 알린다. */
internal fun OutboxStore.appendResult(job: Job, causationId: UUID? = null) {
    val envelope = EventEnvelope.result(job, causationId)
    append(WorkflowEvents.TOPIC_SUFFIX, partitionKey = envelope.aggregateId.toString(), envelope)
}
