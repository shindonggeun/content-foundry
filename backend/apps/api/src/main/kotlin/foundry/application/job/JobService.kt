package foundry.application.job

import foundry.application.ResourceNotFoundException
import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import foundry.application.auth.Actor
import foundry.application.channel.ChannelAccess
import foundry.application.channel.ChannelAction
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.IdempotentRequests
import foundry.application.idempotency.RequestScope
import foundry.application.idempotency.StoredResponse
import foundry.application.stableHash
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class JobService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val audit: AuditStore,
) {
    /**
     * 주제 발굴을 접수한다. 작업과 outbox, 감사, 멱등 기록을 함께 커밋하고 Kafka 는 부르지 않는다.
     *
     * 발굴 범위와 커서가 생기기 전(P2)에는 요청 하나가 실행 하나다. 그래서 멱등 기록의 ID 를 작업 입력에 넣는다.
     */
    @Transactional
    fun startDiscoveryRun(
        actor: Actor,
        channelId: UUID,
        request: IdempotentRequest,
        traceId: String,
        respond: (Job) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.START_JOB)
        return requests.run(RequestScope(actor.userId, channelId), request) { requestId ->
            val job = enqueue(channelId, JobType.DISCOVERY_RUN, mapOf("requestId" to requestId.toString()), traceId)
            audit.record(AuditEvent(actor.userId, channelId, "JOB_REQUESTED", "JOB", job.id, traceId))
            respond(job)
        }
    }

    fun get(actor: Actor, jobId: UUID): Job =
        jobs.findByMember(jobId, actor.userId) ?: throw ResourceNotFoundException()

    private fun enqueue(channelId: UUID, type: JobType, input: Map<String, String>, traceId: String): Job {
        val hash = stableHash(*input.toSortedMap().flatMap { listOf(it.key, it.value) }.toTypedArray())
        val job = jobs.insertReady(NewJob(UUID.randomUUID(), channelId, type, input, hash, traceId))
        outbox.append(type.topicSuffix, partitionKey = job.id.toString(), EventEnvelope.requested(job, job.createdAt))
        return job
    }
}
