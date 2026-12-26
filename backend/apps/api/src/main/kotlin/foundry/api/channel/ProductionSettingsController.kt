package foundry.api.channel

import foundry.api.BodyField
import foundry.api.IntegerField
import foundry.api.TextField
import foundry.api.invalid
import foundry.api.parseUuid
import foundry.api.readJsonObject
import foundry.api.traceId
import foundry.application.auth.Session
import foundry.application.channel.ProductionMode
import foundry.application.channel.ProductionSettings
import foundry.application.channel.ProductionSettingsService
import foundry.application.channel.ProductionSettingsValues
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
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
private val ETAG = Regex("\"([1-9][0-9]{0,8})\"")
private val ID = Regex("[a-z0-9]+(-[a-z0-9]+)*")
private val TIME = Regex("([01][0-9]|2[0-3]):[0-5][0-9]")

private val CHECKS: Map<String, (JsonNode?) -> String?> = mapOf(
    nullable(TextField("voiceId", 1..64, ID)),
    required(TextField("captionPresetId", 1..64, ID)),
    required(IntegerField("targetDurationSeconds", 30L..60)),
    required(IntegerField("targetSceneCount", 2L..20)),
    "productionModePriority" to ::modesProblem,
    nullable(TextField("discoveryTime", 5..5, TIME)),
    required(IntegerField("dailyTopicCount", 1L..3)),
    nullable(TextField("defaultPublishTime", 5..5, TIME)),
)

class ProductionSettingsResponse(
    val channelId: UUID,
    val version: Int,
    val usingDefaults: Boolean,
    val updatedAt: Instant,
    val zoneId: String,
    val settings: ProductionSettingsBody,
)

/** 요청 본문과 같은 모양이다. */
class ProductionSettingsBody(
    val voiceId: String?,
    val captionPresetId: String,
    val targetDurationSeconds: Int,
    val targetSceneCount: Int,
    val productionModePriority: List<ProductionMode>,
    val discoveryTime: String?,
    val dailyTopicCount: Int,
    val defaultPublishTime: String?,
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
    ): ResponseEntity<ProductionSettingsResponse> = settings.save(
        session.actor,
        parseUuid("channelId", channelId),
        request.expectedVersion(),
        request.readJsonObject(CHECKS).toValues(),
        request.traceId,
    ).toResponse()

    /** 조회가 준 ETag 하나만 받는다. `*` 와 약한 ETag 는 어느 버전을 읽었는지 알려 주지 않는다. */
    private fun HttpServletRequest.expectedVersion(): Int =
        getHeaders(HttpHeaders.IF_MATCH).toList().singleOrNull()?.let(ETAG::matchEntire)?.groupValues?.get(1)?.toInt()
            ?: invalid(HttpHeaders.IF_MATCH, "조회 응답의 ETag 하나가 필요합니다")

    private fun ProductionSettings.toResponse(): ResponseEntity<ProductionSettingsResponse> {
        val body = ProductionSettingsBody(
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
            .body(ProductionSettingsResponse(channelId, version, usingDefaults, updatedAt, zoneId, body))
    }
}

private fun required(field: BodyField): Pair<String, (JsonNode?) -> String?> = field.name to field::problem

/** 키는 있어야 하고 값은 null 이어도 된다. */
private fun nullable(field: BodyField): Pair<String, (JsonNode?) -> String?> =
    field.name to { value -> if (value?.isNull == true) null else field.problem(value) }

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
    voiceId = this["voiceId"].stringValue(null),
    captionPresetId = this["captionPresetId"].stringValue(),
    targetDurationSeconds = this["targetDurationSeconds"].intValue(),
    targetSceneCount = this["targetSceneCount"].intValue(),
    productionModePriority = this["productionModePriority"].modes().filterNotNull(),
    discoveryTime = this["discoveryTime"].stringValue(null)?.let(LocalTime::parse),
    dailyTopicCount = this["dailyTopicCount"].intValue(),
    defaultPublishTime = this["defaultPublishTime"].stringValue(null)?.let(LocalTime::parse),
)
