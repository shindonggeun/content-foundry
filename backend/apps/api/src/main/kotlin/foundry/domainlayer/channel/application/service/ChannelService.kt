package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.ChannelNameStore
import foundry.domainlayer.channel.application.port.out.ChannelStore
import foundry.domainlayer.channel.application.port.out.MemberChannel
import foundry.domainlayer.channel.application.port.out.NewChannel
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

/** [nextCursor] 는 이 쪽의 마지막 slug 다. 다음 쪽이 없으면 null. */
class ChannelPage(val items: List<MemberChannel>, val nextCursor: String?)

@Service
class ChannelService(
    private val access: ChannelAccess,
    private val channels: ChannelStore,
    private val names: ChannelNameStore,
    private val requests: IdempotentRequests,
    private val audit: AuditStore,
) {
    /** 관리자만 만들 수 있고, 만든 사람이 OWNER 가 된다. 채널과 멤버십, 감사, 멱등 기록을 함께 커밋한다. */
    @Transactional
    fun create(
        actor: Actor,
        channel: NewChannel,
        request: IdempotentRequest,
        traceId: String,
        respond: (MemberChannel) -> StoredResponse,
    ): StoredResponse {
        if (!actor.admin) throw ActionNotAllowedException()
        return requests.run(RequestScope(actor.userId, channelId = null), request) {
            requireKnown(channel)
            val created = channels.insert(UUID.randomUUID(), channel)
                ?: throw UnprocessableRequestException(mapOf("slug" to "이미 쓰는 slug 입니다"))
            channels.addMember(created.id, actor.userId, ChannelRole.OWNER)
            audit.record(AuditEvent(actor.userId, created.id, "CHANNEL_CREATED", "CHANNEL", created.id, traceId))
            respond(MemberChannel(created, ChannelRole.OWNER))
        }
    }

    fun list(actor: Actor, after: String?, limit: Int, archived: Boolean = false): ChannelPage {
        val found = if (archived) {
            channels.findArchivedByMember(actor.userId, after, limit + 1)
        } else {
            channels.findByMember(actor.userId, after, limit + 1)
        }
        val items = found.take(limit)
        return ChannelPage(items, if (found.size > limit) items.last().channel.slug else null)
    }

    /** 이름만 바꾼다. 지금 이름과 같으면 아무것도 쓰지 않는다. 동시에 바꾸면 나중에 커밋한 이름이 남는다. */
    @Transactional
    fun rename(actor: Actor, channelId: UUID, name: String, traceId: String): MemberChannel {
        val role = access.require(actor, channelId, ChannelAction.MANAGE_SETTINGS)
        val before = names.lock(channelId) ?: throw ResourceNotFoundException()
        if (before.name == name) return MemberChannel(before, role)
        val renamed = names.rename(channelId, name)
        val details = mapOf("from" to before.name, "to" to renamed.name)
        audit.record(AuditEvent(actor.userId, channelId, "CHANNEL_RENAMED", "CHANNEL", channelId, traceId, details))
        return MemberChannel(renamed, role)
    }

    private fun requireKnown(channel: NewChannel) {
        val reasons = buildMap {
            if (channel.locale !in LOCALES) put("locale", "모르는 locale 입니다. ko-KR 처럼 적습니다")
            if (channel.zoneId !in ZoneId.getAvailableZoneIds()) {
                put("zoneId", "모르는 zoneId 입니다. Asia/Seoul 처럼 적습니다")
            }
        }
        if (reasons.isNotEmpty()) throw UnprocessableRequestException(reasons)
    }

    private companion object {
        /** 언어가 없는 루트 로케일(und)은 뺀다. */
        val LOCALES = Locale.getAvailableLocales().filter { it.language.isNotEmpty() }.map { it.toLanguageTag() }.toSet()
    }
}
