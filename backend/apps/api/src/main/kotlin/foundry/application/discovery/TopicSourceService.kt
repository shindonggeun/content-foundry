package foundry.application.discovery

import foundry.application.ResourceNotFoundException
import foundry.application.UnprocessableRequestException
import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import foundry.application.auth.Actor
import foundry.application.channel.ChannelAccess
import foundry.application.channel.ChannelAction
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.IdempotentRequests
import foundry.application.idempotency.RequestScope
import foundry.application.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

private const val MAX_ACTIVE_SOURCES = 20

@Service
class TopicSourceService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val sources: TopicSourceStore,
    private val audit: AuditStore,
) {
    @Transactional
    fun register(
        actor: Actor,
        channelId: UUID,
        name: String,
        url: String,
        request: IdempotentRequest,
        traceId: String,
        respond: (TopicSource) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.MANAGE_SETTINGS)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val address = feedUrl(url) ?: refuse("https 의 공개 DNS 이름만 받습니다. 계정 정보와 포트는 적지 않습니다")
            if (sources.lockAndCount(channelId) >= MAX_ACTIVE_SOURCES) {
                refuse("출처는 ${MAX_ACTIVE_SOURCES}개까지입니다. 쓰지 않는 출처를 보관한 뒤 등록합니다")
            }
            val source = sources.insert(UUID.randomUUID(), channelId, name, address, actor.userId)
                ?: refuse("이미 등록한 주소입니다")
            record(actor, source, "TOPIC_SOURCE_REGISTERED", traceId)
            respond(source)
        }
    }

    /** 보관하지 않은 출처. 한도가 있어 쪽을 나누지 않는다. */
    fun list(actor: Actor, channelId: UUID): List<TopicSource> {
        access.require(actor, channelId, ChannelAction.VIEW)
        return sources.findActive(channelId)
    }

    /** 이미 보관했으면 아무것도 쓰지 않는다. */
    @Transactional
    fun archive(actor: Actor, sourceId: UUID, traceId: String): TopicSource {
        access.require(actor, find(actor, sourceId).channelId, ChannelAction.MANAGE_SETTINGS)
        val archived = sources.archive(sourceId) ?: return find(actor, sourceId)
        record(actor, archived, "TOPIC_SOURCE_ARCHIVED", traceId)
        return archived
    }

    private fun find(actor: Actor, sourceId: UUID) =
        sources.findByMember(sourceId, actor.userId) ?: throw ResourceNotFoundException()

    private fun refuse(reason: String): Nothing = throw UnprocessableRequestException(mapOf("url" to reason))

    private fun record(actor: Actor, source: TopicSource, action: String, traceId: String) =
        audit.record(AuditEvent(actor.userId, source.channelId, action, "TOPIC_SOURCE", source.id, traceId))
}
