package foundry.domainlayer.channel.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.ProductionMode
import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.expectedVersion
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
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.LocalTime
import java.util.UUID

private const val PATH = "/api/v1/channels/{channelId}/production-settings"
private val ID = Regex("[a-z0-9]+(-[a-z0-9]+)*")
private val TIME = Regex("([01][0-9]|2[0-3]):[0-5][0-9]")

private val FIELDS = listOf(
    TextField("defaultVideoTool", 1..32, Regex(VideoTool.entries.joinToString("|")), required = false, nullable = false),
    TextField("voiceSource", 1..32, Regex(VoiceSource.entries.joinToString("|")), required = false, nullable = false),
    TextField("voiceId", 1..64, ID, nullable = true),
    TextField("captionPresetId", 1..64, ID),
    IntegerField("targetDurationSeconds", 30L..60),
    IntegerField("targetSceneCount", 2L..20),
    TextField("discoveryTime", 5..5, TIME, nullable = true),
    IntegerField("dailyTopicCount", 1L..3),
    TextField("defaultPublishTime", 5..5, TIME, nullable = true),
)
private val CHECKS: Map<String, (JsonNode?) -> String?> =
    FIELDS.associate { it.name to it::problem } + ("productionModePriority" to ::modesProblem)

class ProductionSettingsResponse(
    val channelId: UUID,
    val version: Int,
    val usingDefaults: Boolean,
    /** false 면 [settings] 의 voiceSource 는 고른 것이 아니라 음색 유무로 읽은 것이다. */
    val voiceSourceChosen: Boolean,
    val updatedAt: Instant,
    val zoneId: String,
    val settings: ProductionSettingsBody,
)

/** 요청 본문과 같은 모양이다. [voiceSource] 는 고른 적이 없어도 지금 쓰는 방식을 답한다. */
class ProductionSettingsBody(
    val voiceId: String?,
    val captionPresetId: String,
    val targetDurationSeconds: Int,
    val targetSceneCount: Int,
    val productionModePriority: List<ProductionMode>,
    val discoveryTime: String?,
    val dailyTopicCount: Int,
    val defaultPublishTime: String?,
    val defaultVideoTool: VideoTool,
    val voiceSource: VoiceSource,
)

@RestController
@Profile("api")
class ProductionSettingsController(private val settings: ProductionSettingsService) {
    @GetMapping(PATH)
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
    ): ResponseEntity<ProductionSettingsResponse> =
        settings.get(session.actor, parseUuid("channelId", channelId)).toResponse()

    @PutMapping(PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun update(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<ProductionSettingsResponse> {
        val id = parseUuid("channelId", channelId)
        val version = request.expectedVersion()
        val body = request.readJsonObject(CHECKS)
        return settings.save(
            session.actor,
            id,
            version,
            body.toValues(),
            request.traceId,
            preserveVideoTool = !body.has("defaultVideoTool"),
        ).toResponse()
    }

    private fun ProductionSettings.toResponse(): ResponseEntity<ProductionSettingsResponse> {
        val body = ProductionSettingsBody(
            defaultVideoTool = values.defaultVideoTool,
            voiceSource = values.voiceSource,
            voiceId = values.voiceId,
            captionPresetId = values.captionPresetId,
            targetDurationSeconds = values.targetDurationSeconds,
            targetSceneCount = values.targetSceneCount,
            productionModePriority = values.productionModePriority,
            // 초가 0 인 LocalTime 은 HH:mm 으로 적힌다
            discoveryTime = values.discoveryTime?.toString(),
            dailyTopicCount = values.dailyTopicCount,
            defaultPublishTime = values.defaultPublishTime?.toString(),
        )
        return ResponseEntity.ok().eTag("\"$version\"")
            .body(
                ProductionSettingsResponse(
                    channelId, version, usingDefaults, values.chosenVoiceSource != null, updatedAt, zoneId, body,
                ),
            )
    }
}

private fun modesProblem(value: JsonNode?): String? = when {
    value == null || value.isNull -> "필수입니다"
    !value.isArray || value.isEmpty || null in value.modes() || value.modes().toSet().size < value.size() ->
        "${ProductionMode.entries.joinToString()} 를 겹치지 않게 하나 이상 적습니다"
    else -> null
}

private fun JsonNode.modes(): List<ProductionMode?> =
    values().map { node -> ProductionMode.entries.find { it.name == node.stringValue("") } }

/** [CHECKS] 를 통과한 본문만 넘긴다. */
private fun JsonNode.toValues() = ProductionSettingsValues(
    defaultVideoTool = this["defaultVideoTool"]?.stringValue()?.let(VideoTool::valueOf) ?: VideoTool.MUSE,
    chosenVoiceSource = this["voiceSource"]?.stringValue()?.let(VoiceSource::valueOf),
    voiceId = this["voiceId"].stringValue(null),
    captionPresetId = this["captionPresetId"].stringValue(),
    targetDurationSeconds = this["targetDurationSeconds"].intValue(),
    targetSceneCount = this["targetSceneCount"].intValue(),
    productionModePriority = this["productionModePriority"].modes().filterNotNull(),
    discoveryTime = this["discoveryTime"].stringValue(null)?.let(LocalTime::parse),
    dailyTopicCount = this["dailyTopicCount"].intValue(),
    defaultPublishTime = this["defaultPublishTime"].stringValue(null)?.let(LocalTime::parse),
)
