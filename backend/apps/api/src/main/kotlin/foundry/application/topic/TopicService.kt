package foundry.application.topic

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class TopicService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val topics: TopicStore,
    private val audit: AuditStore,
) {
    /** 사람이 고른 주제를 등록한다. 이미 고른 것이라 [TopicStatus.TRIAGED] 로 시작하고, 승인 기록은 만들지 않는다. */
    @Transactional
    fun create(
        actor: Actor,
        channelId: UUID,
        topic: NewTopic,
        request: IdempotentRequest,
        traceId: String,
        respond: (Topic) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val created = topics.insert(UUID.randomUUID(), channelId, topic, TopicStatus.TRIAGED)
            audit.record(AuditEvent(actor.userId, channelId, "TOPIC_CREATED", "TOPIC", created.id, traceId))
            respond(created)
        }
    }
}
