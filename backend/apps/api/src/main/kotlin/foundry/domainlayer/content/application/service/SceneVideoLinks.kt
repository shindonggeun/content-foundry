package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.SceneVideoStore
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.RevisionSceneVideos
import foundry.domainlayer.content.domain.model.SceneVideo
import foundry.domainlayer.content.domain.model.SceneVideoInput
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [voiceSource] 는 이 대본이 따르는 음성 방식이다. */
class VoicedSceneVideos(val videos: RevisionSceneVideos, val voiceSource: VoiceSource)

@Service
class SceneVideoLinks(
    private val contents: ContentStore,
    private val access: ChannelAccess,
    private val videos: SceneVideoStore,
    private val voiceSources: RevisionVoiceSource,
    private val audit: AuditStore,
) {
    /** 연결과 음성 방식을 따로 읽으므로 한 시점의 값을 본다. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun get(actor: Actor, revisionId: UUID): VoicedSceneVideos = find(actor, revisionId).voiced()

    /** [input]이 null이면 연결만 푼다. 파일과 대본 revision은 유지한다. */
    @Transactional
    fun change(
        actor: Actor,
        revisionId: UUID,
        sceneId: UUID,
        expectedVersion: Int,
        input: SceneVideoInput?,
        traceId: String,
    ): VoicedSceneVideos {
        val member = contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()
        val channelId = member.channelId
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        val content = contents.lock(channelId, member.id) ?: throw ResourceNotFoundException()
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        val current = find(actor, revisionId)
        val scene = current.scenes.find { it.sceneId == sceneId } ?: throw ResourceNotFoundException()
        if (content.version != expectedVersion) throw VersionConflictException()
        contents.requireActiveTarget(channelId, content.id)
        val next = content.state.afterSceneVideoChange() ?: throw ContentStateConflictException(content.state)
        val saved = scene.video
        val video = input?.over(saved)
        if (saved == video) return current.voiced()

        if (video == null) {
            videos.delete(channelId, sceneId)
        } else {
            validate(channelId, scene.durationMs, video)
            videos.save(channelId, sceneId, video)
        }
        contents.changeState(content, next)
        val action = if (video == null) "SCENE_VIDEO_UNLINKED" else "SCENE_VIDEO_LINKED"
        // 뒤에 파일을 바꾸거나 확인을 거둬도 어느 파일을 듣고 확인했는지 남는다
        val details = video?.let { mapOf("assetId" to "${it.assetId}", "voiceChecked" to "${it.voiceChecked}") }.orEmpty()
        audit.record(AuditEvent(actor.userId, channelId, action, "SCENE", sceneId, traceId, details))
        if (video?.voiceChecked == true && !(saved?.assetId == video.assetId && saved.voiceChecked)) {
            audit.record(AuditEvent(actor.userId, channelId, "SCENE_VIDEO_VOICE_CHECKED", "SCENE", sceneId, traceId, details))
        }
        return get(actor, revisionId)
    }

    private fun find(actor: Actor, revisionId: UUID): RevisionSceneVideos =
        videos.findCurrentByMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()

    private fun RevisionSceneVideos.voiced() = VoicedSceneVideos(this, voiceSources.find(channelId, revisionId))

    private fun validate(channelId: UUID, sceneDurationMs: Int, video: SceneVideo) {
        val asset = videos.findAsset(channelId, video.assetId) ?: throw ResourceNotFoundException()
        if (!asset.readyVideo) throw UnprocessableRequestException(mapOf("assetId" to "확정한 영상 파일만 연결할 수 있습니다"))
        val problems = buildMap {
            if (!video.isVertical) put("width", "표시 크기의 비율은 세로 9:16이어야 합니다")
            if (video.durationMs < sceneDurationMs) put("durationMs", "확인한 영상 길이가 장면보다 짧습니다")
            if (asset.durationMs == null || asset.durationMs < sceneDurationMs) {
                put("assetId", "업로드할 때 기록한 영상 길이가 장면보다 짧습니다")
            }
            if (video.voiceChecked && !video.hasAudio) put("voiceChecked", "소리가 없는 영상의 목소리는 확인할 수 없습니다")
        }
        if (problems.isNotEmpty()) throw UnprocessableRequestException(problems)
    }
}
