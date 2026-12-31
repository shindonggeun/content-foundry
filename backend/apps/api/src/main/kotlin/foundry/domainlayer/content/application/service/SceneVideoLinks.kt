package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.SceneVideoStore
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.RevisionSceneVideos
import foundry.domainlayer.content.domain.model.SceneVideo
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class SceneVideoLinks(
    private val contents: ContentStore,
    private val access: ChannelAccess,
    private val videos: SceneVideoStore,
    private val audit: AuditStore,
) {
    fun get(actor: Actor, revisionId: UUID): RevisionSceneVideos =
        videos.findCurrentByMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()

    /** [video]가 null이면 연결만 푼다. 파일과 대본 revision은 유지한다. */
    @Transactional
    fun change(
        actor: Actor,
        revisionId: UUID,
        sceneId: UUID,
        expectedVersion: Int,
        video: SceneVideo?,
        traceId: String,
    ): RevisionSceneVideos {
        val member = contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()
        val channelId = member.channelId
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        val content = contents.lock(channelId, member.id) ?: throw ResourceNotFoundException()
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        val current = get(actor, revisionId)
        val scene = current.scenes.find { it.sceneId == sceneId } ?: throw ResourceNotFoundException()
        if (content.version != expectedVersion) throw VersionConflictException()
        contents.requireActiveTarget(channelId, content.id)
        val next = content.state.afterSceneVideoChange() ?: throw ContentStateConflictException(content.state)
        if (scene.video == video) return current

        if (video == null) {
            videos.delete(channelId, sceneId)
        } else {
            validate(channelId, scene.durationMs, video)
            videos.save(channelId, sceneId, video)
        }
        contents.changeState(content, next)
        val action = if (video == null) "SCENE_VIDEO_UNLINKED" else "SCENE_VIDEO_LINKED"
        audit.record(AuditEvent(actor.userId, channelId, action, "SCENE", sceneId, traceId))
        return get(actor, revisionId)
    }

    private fun validate(channelId: UUID, sceneDurationMs: Int, video: SceneVideo) {
        val asset = videos.findAsset(channelId, video.assetId) ?: throw ResourceNotFoundException()
        if (!asset.readyVideo) throw UnprocessableRequestException(mapOf("assetId" to "확정한 영상 파일만 연결할 수 있습니다"))
        val problems = buildMap {
            if (!video.isVertical) put("width", "표시 크기의 비율은 세로 9:16이어야 합니다")
            if (video.durationMs < sceneDurationMs) put("durationMs", "확인한 영상 길이가 장면보다 짧습니다")
            if (asset.durationMs == null || asset.durationMs < sceneDurationMs) {
                put("assetId", "업로드할 때 기록한 영상 길이가 장면보다 짧습니다")
            }
        }
        if (problems.isNotEmpty()) throw UnprocessableRequestException(problems)
    }
}
