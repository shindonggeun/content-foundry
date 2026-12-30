package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.content.application.service.SceneVideoService
import foundry.domainlayer.content.application.service.ToolChange
import foundry.domainlayer.content.domain.model.VideoPrompt
import foundry.domainlayer.content.domain.model.videoTools
import foundry.global.web.TextField
import foundry.global.web.invalid
import foundry.global.web.parseUuid
import foundry.global.web.readJsonObject
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController

private const val SCENE_PATH = "/api/v1/revisions/{revisionId}/scenes/{sceneId}"
private val tagPattern = Regex(""""[1-9][0-9]{0,9}-(0|[1-9][0-9]{0,9})"""")
private val toolField = TextField("tool", 1..32, Regex(VideoTool.entries.joinToString("|")))

@RestController
@Profile("api")
class SceneVideoController(private val service: SceneVideoService) {
    @GetMapping("/api/v1/video-tools")
    fun list() = videoTools.values.toList()

    @GetMapping("$SCENE_PATH/video-prompt")
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        @PathVariable sceneId: String,
    ) = service.prompt(session.actor, parseUuid("revisionId", revisionId), parseUuid("sceneId", sceneId)).response()

    @PutMapping("$SCENE_PATH/video-tool", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun select(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        @PathVariable sceneId: String,
        request: HttpServletRequest,
    ): ResponseEntity<VideoPrompt> {
        val tag = request.getHeaders("If-Match").toList().singleOrNull()?.takeIf(tagPattern::matches)
            ?: invalid("If-Match", "프롬프트 조회 응답의 ETag 하나가 필요합니다")
        val body = request.readJsonObject(mapOf("tool" to toolField::problem))
        val tool = VideoTool.valueOf(body["tool"].stringValue())
        return service.prompt(
            session.actor, parseUuid("revisionId", revisionId), parseUuid("sceneId", sceneId),
            ToolChange(tool, tag, request.traceId),
        ).response()
    }

    private fun VideoPrompt.response() = ResponseEntity.ok().eTag(selection.tag()).body(this)
}
