package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.service.SceneVideoLinks
import foundry.domainlayer.content.application.service.VoicedSceneVideos
import foundry.domainlayer.content.domain.model.SceneVideo
import foundry.domainlayer.content.domain.model.SceneVideoInput
import foundry.global.web.BooleanField
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.expectedVersion
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val REVISION_PATH = "/api/v1/revisions/{revisionId}"
private const val VIDEO_PATH = "$REVISION_PATH/scenes/{sceneId}/video"
private val POSITIVE_INT = 1L..Int.MAX_VALUE.toLong()

class RevisionSceneVideosResponse(
    val revisionId: UUID,
    val remainingScenes: Int,
    val voiceSource: VoiceSource,
    val scenes: List<SceneVideoStatusResponse>,
)

class SceneVideoStatusResponse(
    val sceneId: UUID,
    val seq: Int,
    val durationMs: Int,
    val ready: Boolean,
    val remake: Boolean,
    val video: SceneVideoResponse?,
)

class SceneVideoResponse(
    val assetId: UUID,
    val tool: VideoTool,
    val visibleWatermark: Boolean,
    val width: Int,
    val height: Int,
    val durationMs: Int,
    val hasAudio: Boolean,
    val voiceChecked: Boolean,
    val includeSourceAudio: Boolean,
)

@RestController
@Profile("api")
class SceneVideoLinkController(private val links: SceneVideoLinks) {
    @GetMapping("$REVISION_PATH/scene-videos")
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
    ): ResponseEntity<RevisionSceneVideosResponse> =
        links.get(session.actor, parseUuid("revisionId", revisionId)).toResponse()

    @PutMapping(VIDEO_PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun link(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        @PathVariable sceneId: String,
        request: HttpServletRequest,
    ): ResponseEntity<RevisionSceneVideosResponse> = links.change(
        session.actor, parseUuid("revisionId", revisionId), parseUuid("sceneId", sceneId),
        request.expectedVersion(), request.readVideo(), request.traceId,
    ).toResponse()

    @DeleteMapping(VIDEO_PATH)
    fun unlink(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        @PathVariable sceneId: String,
        request: HttpServletRequest,
    ): ResponseEntity<RevisionSceneVideosResponse> = links.change(
        session.actor, parseUuid("revisionId", revisionId), parseUuid("sceneId", sceneId),
        request.expectedVersion(), input = null, traceId = request.traceId,
    ).toResponse()
}

private fun HttpServletRequest.readVideo(): SceneVideoInput {
    val body = readTextFields(
        TextField("assetId", 36..36, UUID_TEXT),
        TextField("tool", 1..32, Regex("MUSE|GOOGLE_FLOW")),
        BooleanField("visibleWatermark"),
        IntegerField("width", POSITIVE_INT),
        IntegerField("height", POSITIVE_INT),
        IntegerField("durationMs", POSITIVE_INT),
        BooleanField("hasAudio", required = false),
        BooleanField("voiceChecked", required = false),
    )
    return SceneVideoInput(
        UUID.fromString(body.getValue("assetId")),
        VideoTool.valueOf(body.getValue("tool")),
        body.getValue("visibleWatermark").toBooleanStrict(),
        body.getValue("width").toInt(),
        body.getValue("height").toInt(),
        body.getValue("durationMs").toInt(),
        body["hasAudio"]?.toBooleanStrict(),
        body["voiceChecked"]?.toBooleanStrict(),
    )
}

private fun VoicedSceneVideos.toResponse(): ResponseEntity<RevisionSceneVideosResponse> =
    ResponseEntity.ok().eTag("\"${videos.version}\"").body(
        RevisionSceneVideosResponse(videos.revisionId, videos.remainingScenes, voiceSource, videos.scenes.map {
            SceneVideoStatusResponse(it.sceneId, it.seq, it.durationMs, it.ready, it.remake, it.video?.toResponse(voiceSource))
        }),
    )

private fun SceneVideo.toResponse(source: VoiceSource) = SceneVideoResponse(
    assetId, tool, visibleWatermark, width, height, durationMs, hasAudio, voiceChecked, includeSourceAudio(source),
)
