package foundry.domainlayer.asset.adapter.`in`.web

import foundry.domainlayer.asset.application.service.AssetRightsService
import foundry.domainlayer.asset.domain.model.AssetRights
import foundry.domainlayer.asset.domain.model.AssetRightsDecision
import foundry.domainlayer.asset.domain.model.CurrentAssetRights
import foundry.domainlayer.asset.domain.model.NewAssetRights
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.auth.domain.model.Session
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import foundry.global.web.TextField
import foundry.global.web.UTC_INSTANT
import foundry.global.web.UUID_TEXT
import foundry.global.web.idempotencyKey
import foundry.global.web.parseInstant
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private val DECISION = TextField("decision", 1..16, Regex(AssetRightsDecision.entries.joinToString("|")))
private val LINE = ONE_LINE_TEXT.withoutHiddenText()
private val TOOL_NAME = TextField("toolName", 1..100, LINE, required = false)
private val LICENSE_NAME = TextField("licenseName", 1..100, LINE, required = false)
private val SOURCE = TextField("source", 1..500, LINE, required = false)
private val ATTRIBUTION_TEXT = TextField("attributionText", 1..300, LINE, required = false)
private val EVIDENCE_ASSET_ID = TextField("evidenceAssetId", 36..36, UUID_TEXT, required = false)
private val EXPIRES_AT = TextField("expiresAt", 20..30, UTC_INSTANT, required = false)
private val NOTE = TextField("note", 1..500, MULTI_LINE_TEXT.withoutHiddenText(), required = false)
private val LAST_RIGHTS_ID = TextField("lastRightsId", 36..36, UUID_TEXT, required = false)

/** `contracts/openapi.yaml` 의 `AssetRights`. */
class AssetRightsResponse(val assetId: UUID, val rightsStatus: RightsStatus, val rights: AssetRightsRecordResponse?)

class AssetRightsRecordResponse(
    val rightsId: UUID,
    val decision: AssetRightsDecision,
    val toolName: String?,
    val licenseName: String?,
    val source: String?,
    val attributionText: String?,
    val evidenceAssetId: UUID?,
    val expiresAt: Instant?,
    val note: String?,
    val confirmedBy: UUID,
    val confirmedAt: Instant,
    val expired: Boolean,
)

@RestController
@Profile("api")
class AssetRightsController(private val rights: AssetRightsService, private val json: JsonMapper) {
    @GetMapping("/api/v1/assets/{assetId}/rights")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable assetId: String): AssetRightsResponse =
        rights.get(session.actor, parseUuid("assetId", assetId)).toResponse()

    @PostMapping("/api/v1/assets/{assetId}/rights", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun confirm(
        @AuthenticationPrincipal session: Session,
        @PathVariable assetId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val asset = parseUuid("assetId", assetId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(
            DECISION, TOOL_NAME, LICENSE_NAME, SOURCE, ATTRIBUTION_TEXT, EVIDENCE_ASSET_ID, EXPIRES_AT, NOTE, LAST_RIGHTS_ID,
        )
        val reviewed = NewAssetRights(
            decision = AssetRightsDecision.valueOf(body.getValue("decision")),
            toolName = body["toolName"],
            licenseName = body["licenseName"],
            source = body["source"],
            attributionText = body["attributionText"],
            evidenceAssetId = body["evidenceAssetId"]?.let(UUID::fromString),
            expiresAt = body["expiresAt"]?.let { parseInstant("/expiresAt", it) },
            note = body["note"],
            lastRightsId = body["lastRightsId"]?.let(UUID::fromString),
        )
        val hash = requestHash("POST", "/api/v1/assets/$asset/rights", body)
        return rights.confirm(
            session.actor, asset, reviewed, IdempotentRequest("confirmAssetRights", key, hash), request.traceId,
        ) { StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(it.toResponse())) }.toResponseEntity()
    }

    private fun CurrentAssetRights.toResponse() = AssetRightsResponse(assetId, status, rights?.toResponse())

    private fun AssetRights.toResponse() = AssetRightsRecordResponse(
        rightsId = id,
        decision = decision,
        toolName = toolName,
        licenseName = licenseName,
        source = source,
        attributionText = attributionText,
        evidenceAssetId = evidenceAssetId,
        expiresAt = expiresAt,
        note = note,
        confirmedBy = confirmedBy,
        confirmedAt = confirmedAt,
        expired = expired,
    )
}
