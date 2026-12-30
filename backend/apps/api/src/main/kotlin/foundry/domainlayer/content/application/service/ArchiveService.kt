package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ArchiveStore
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class ArchiveService(
    private val archives: ArchiveStore,
    private val contents: ContentStore,
    private val access: ChannelAccess,
    private val audit: AuditStore,
) {
    @Transactional
    fun channel(actor: Actor, channelId: UUID, archived: Boolean, traceId: String) {
        change(actor, channelId, null, archived, traceId)
    }

    @Transactional
    fun content(actor: Actor, contentId: UUID, archived: Boolean, traceId: String) {
        val content = contents.findByMember(contentId, actor.userId) ?: throw ResourceNotFoundException()
        change(actor, content.channelId, contentId, archived, traceId)
    }

    private fun change(actor: Actor, channelId: UUID, contentId: UUID?, archived: Boolean, traceId: String) {
        val action = if (contentId == null) ChannelAction.MANAGE_SETTINGS else ChannelAction.EDIT_CONTENT
        access.require(actor, channelId, action)
        val before = archives.lockedStatus(channelId, contentId) ?: throw ResourceNotFoundException()
        access.require(actor, channelId, action)
        if (before == archived) return
        if (archived) archives.blocker(channelId, contentId)?.let { throw ContentStateConflictException(it) }
        archives.setArchived(channelId, contentId, archived)
        val type = if (contentId == null) "CHANNEL" else "CONTENT"
        val event = if (archived) "${type}_ARCHIVED" else "${type}_RESTORED"
        audit.record(AuditEvent(actor.userId, channelId, event, type, contentId ?: channelId, traceId))
    }
}
