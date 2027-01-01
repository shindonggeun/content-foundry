package foundry.domainlayer.production.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.production.application.service.ChosenScene
import foundry.domainlayer.production.application.service.SceneRemakes
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.idempotencyKey
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

private val PRODUCTION_ID = TextField("productionId", 36..36, UUID_TEXT)
private val SCENE_ID = TextField("sceneId", 36..36, UUID_TEXT)

@RestController
@Profile("api")
class SceneRemakeController(private val remakes: SceneRemakes, private val json: JsonMapper) {
    @PostMapping("/api/v1/contents/{contentId}/scene-remakes", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun remake(
        @AuthenticationPrincipal session: Session,
        @PathVariable contentId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val content = parseUuid("contentId", contentId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(PRODUCTION_ID, SCENE_ID)
        val chosen = ChosenScene(
            productionId = UUID.fromString(body.getValue(PRODUCTION_ID.name)), sceneId = UUID.fromString(body.getValue(SCENE_ID.name)),
        )
        val hash = requestHash("POST", "/api/v1/contents/$content/scene-remakes", body)
        val accepted = IdempotentRequest("remakeScene", key, hash)
        return remakes.remake(session.actor, content, chosen, accepted, request.traceId) {
            StoredResponse(HttpStatus.ACCEPTED.value(), json.writeValueAsString(it.toResponse()))
        }.toResponseEntity()
    }
}
