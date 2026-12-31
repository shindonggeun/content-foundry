package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.SceneToolStore
import foundry.domainlayer.content.domain.model.SceneTool
import foundry.domainlayer.content.domain.model.VideoPrompt
import foundry.domainlayer.content.domain.model.videoTools
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class SceneVideoService(
    private val contents: ContentStore,
    private val access: ChannelAccess,
    private val settings: ProductionSettingsStore,
    private val choices: SceneToolStore,
    private val voiceSources: RevisionVoiceSource,
    private val audit: AuditStore,
) {
    @Transactional
    fun prompt(actor: Actor, revisionId: UUID, sceneId: UUID, change: ToolChange? = null): VideoPrompt {
        val member = contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()
        val channel = member.channelId
        val content = if (change == null) member else {
            access.require(actor, channel, ChannelAction.EDIT_CONTENT)
            contents.lock(channel, member.id) ?: throw ResourceNotFoundException()
        }
        val current = content.currentRevision?.takeIf { it.id == revisionId } ?: throw ResourceNotFoundException()
        val scene = contents.findRevisionByMember(content.id, current.revisionNo, actor.userId)
            ?.scenes?.find { it.id == sceneId } ?: throw ResourceNotFoundException()
        val defaults = checkNotNull(settings.findCurrent(channel))
        val choice = choices.find(sceneId)
        val selected = SceneTool(sceneId, choice?.tool ?: defaults.values.defaultVideoTool, choice?.version ?: 0, defaults.version)
        val voice = voiceSources.find(channel, revisionId)
        if (change == null) return selected.prompt(scene.content, voice)
        if (change.tag != selected.tag()) throw VersionConflictException()
        videoTools.getValue(change.tool).problem(scene.content.durationMs)?.let {
            throw UnprocessableRequestException(mapOf("tool" to it))
        }
        if (choice?.tool == change.tool) return selected.prompt(scene.content, voice)
        choices.save(sceneId, change.tool)
        audit.record(AuditEvent(actor.userId, channel, "SCENE_VIDEO_TOOL_CHANGED", "SCENE", sceneId, change.traceId))
        return selected.copy(tool = change.tool, version = selected.version + 1).prompt(scene.content, voice)
    }
}

class ToolChange(val tool: VideoTool, val tag: String, val traceId: String)
