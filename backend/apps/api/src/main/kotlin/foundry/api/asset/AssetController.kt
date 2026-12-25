package foundry.api.asset

import foundry.api.IntegerField
import foundry.api.TextField
import foundry.api.UUID_TEXT
import foundry.api.idempotencyKey
import foundry.api.parseUuid
import foundry.api.readTextFields
import foundry.api.toResponseEntity
import foundry.api.traceId
import foundry.application.asset.Asset
import foundry.application.asset.AssetContentService
import foundry.application.asset.AssetImportService
import foundry.application.asset.AssetKind
import foundry.application.asset.AssetStatus
import foundry.application.asset.NewUpload
import foundry.application.asset.RightsStatus
import foundry.application.auth.Session
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.StoredResponse
import foundry.application.idempotency.requestHash
import foundry.application.provider.SourceMode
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

private const val UPLOADS_PATH = "/api/v1/assets/uploads"
private val CHANNEL_ID = TextField("channelId", 36..36, UUID_TEXT)
private val KIND = TextField("kind", 1..8, Regex(AssetKind.entries.joinToString("|")))
private val MEDIA_TYPE = TextField("mediaType", 1..100)
private val SIZE_BYTES = IntegerField("sizeBytes", 1L..Long.MAX_VALUE)
private val SHA256 = TextField("sha256", 64..64, Regex("[0-9a-f]{64}"))
private val DURATION_MS = IntegerField("durationMs", 1L..Int.MAX_VALUE, required = false)

/** PostgreSQL 이 저장하지 못하는 글자(NUL, 짝 없는 surrogate)와 공백뿐인 메모를 거절한다. */
private val SOURCE_NOTE = TextField("sourceNote", 1..500, Regex("""(?s)(?=.*\S)[^\x00\x{D800}-\x{DFFF}]+"""))

/** 저장소의 위치(objectKey)는 넣지 않는다. 브라우저는 [contentUrl] 로만 받는다. */
class AssetResponse(
    val assetId: UUID,
    val channelId: UUID,
    val kind: AssetKind,
    val mediaType: String,
    val sizeBytes: Long,
    val sha256: String,
    val durationMs: Int?,
    val sourceMode: SourceMode,
    val rightsStatus: RightsStatus,
    val sourceNote: String?,
    val status: AssetStatus,
    val uploaded: Boolean,
    val createdAt: Instant,
    val expiresAt: Instant,
    val readyAt: Instant?,
    val uploadUrl: String?,
    val contentUrl: String?,
)

@RestController
@Profile("api")
class AssetController(
    private val imports: AssetImportService,
    private val contents: AssetContentService,
    private val json: JsonMapper,
) {
    @PostMapping(UPLOADS_PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(@AuthenticationPrincipal session: Session, request: HttpServletRequest): ResponseEntity<String> {
        val key = request.idempotencyKey()
        val body = request.readTextFields(CHANNEL_ID, KIND, MEDIA_TYPE, SIZE_BYTES, SHA256, DURATION_MS, SOURCE_NOTE)
        val upload = NewUpload(
            channelId = UUID.fromString(body.getValue("channelId")),
            kind = AssetKind.valueOf(body.getValue("kind")),
            mediaType = body.getValue("mediaType"),
            sizeBytes = body.getValue("sizeBytes").toLong(),
            sha256 = body.getValue("sha256"),
            durationMs = body["durationMs"]?.toInt(),
            sourceNote = body.getValue("sourceNote"),
        )
        return imports.create(
            session.actor,
            upload,
            IdempotentRequest("createAssetUpload", key, requestHash("POST", UPLOADS_PATH, body)),
            request.traceId,
        ) { StoredResponse(HttpStatus.CREATED.value(), it.toJson(), location = it.url) }.toResponseEntity()
    }

    /** 요청 본문은 없다. 보내도 읽지 않는다. */
    @PostMapping("/api/v1/assets/{assetId}/complete")
    fun complete(
        @AuthenticationPrincipal session: Session,
        @PathVariable assetId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val asset = parseUuid("assetId", assetId)
        val hash = requestHash("POST", "/api/v1/assets/$asset/complete")
        return imports.complete(
            session.actor,
            asset,
            IdempotentRequest("completeAssetUpload", request.idempotencyKey(), hash),
            request.traceId,
        ) { StoredResponse(HttpStatus.OK.value(), it.toJson()) }.toResponseEntity()
    }

    @GetMapping("/api/v1/assets/{assetId}")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable assetId: String): AssetResponse =
        contents.get(session.actor, parseUuid("assetId", assetId)).toResponse()

    private fun Asset.toJson(): String = json.writeValueAsString(toResponse())

    private val Asset.url get() = "/api/v1/assets/$id"

    private fun Asset.toResponse() = AssetResponse(
        assetId = id,
        channelId = channelId,
        kind = kind,
        mediaType = mediaType,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        durationMs = durationMs,
        sourceMode = sourceMode,
        rightsStatus = rightsStatus,
        sourceNote = sourceNote,
        status = status,
        uploaded = tempKey != null,
        createdAt = createdAt,
        expiresAt = expiresAt,
        readyAt = readyAt,
        uploadUrl = "$url/content".takeIf { status == AssetStatus.PENDING },
        contentUrl = "$url/content".takeIf { status == AssetStatus.READY },
    )
}
