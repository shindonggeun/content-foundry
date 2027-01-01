package foundry.domainlayer.asset.adapter.`in`.web

import foundry.domainlayer.asset.application.service.AssetContentService
import foundry.domainlayer.asset.application.service.AssetDeletionService
import foundry.domainlayer.asset.application.service.AssetImportService
import foundry.domainlayer.asset.application.service.AssetLibraryService
import foundry.domainlayer.asset.application.service.NewUpload
import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.AssetPosition
import foundry.domainlayer.asset.domain.model.AssetStatus
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseLimit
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
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.temporal.ChronoUnit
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

class AssetPageResponse(val items: List<AssetResponse>, val nextCursor: String?)

class StorageUsageResponse(val fileCount: Long, val totalBytes: Long, val byKind: List<KindUsageResponse>)

class KindUsageResponse(val kind: AssetKind, val fileCount: Long, val totalBytes: Long)

@RestController
@Profile("api")
class AssetController(
    private val imports: AssetImportService,
    private val contents: AssetContentService,
    private val library: AssetLibraryService,
    private val deletions: AssetDeletionService,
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

    @DeleteMapping("/api/v1/assets/{assetId}")
    fun delete(
        @AuthenticationPrincipal session: Session,
        @PathVariable assetId: String,
        request: HttpServletRequest,
    ): ResponseEntity<Void> {
        deletions.delete(session.actor, parseUuid("assetId", assetId), request.traceId)
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/api/v1/channels/{channelId}/assets")
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        @RequestParam(required = false) contentId: String?,
        @RequestParam(required = false) kind: String?,
        @RequestParam(required = false) rightsStatus: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): AssetPageResponse {
        val page = library.list(
            session.actor,
            parseUuid("channelId", channelId),
            kind?.let(::parseKind),
            rightsStatus?.let(::parseRightsStatus),
            cursor?.let(::parseCursor),
            parseLimit(limit),
            contentId?.let { parseUuid("contentId", it) },
        )
        return AssetPageResponse(page.items.map { it.toResponse() }, page.next?.toCursor())
    }

    @GetMapping("/api/v1/channels/{channelId}/storage-usage")
    fun storageUsage(@AuthenticationPrincipal session: Session, @PathVariable channelId: String): StorageUsageResponse {
        val usage = library.usage(session.actor, parseUuid("channelId", channelId))
        return StorageUsageResponse(
            fileCount = usage.sumOf { it.fileCount },
            totalBytes = usage.sumOf { it.totalBytes },
            byKind = usage.map { KindUsageResponse(it.kind, it.fileCount, it.totalBytes) },
        )
    }

    private fun parseKind(value: String): AssetKind =
        AssetKind.entries.find { it.name == value } ?: invalid("kind", "모르는 종류입니다")

    private fun parseRightsStatus(value: String): RightsStatus =
        RightsStatus.entries.find { it.name == value } ?: invalid("rightsStatus", "모르는 권리 상태입니다")

    private fun parseCursor(value: String): AssetPosition {
        val (micros, id) = CURSOR.matchEntire(value)?.destructured ?: invalid("cursor", "앞 응답의 nextCursor 여야 합니다")
        return AssetPosition(Instant.EPOCH.plus(micros.toLong(), ChronoUnit.MICROS), parseUuid("cursor", id))
    }

    /** DB 시각은 마이크로초까지라 잃는 값이 없다. */
    private fun AssetPosition.toCursor() = "${ChronoUnit.MICROS.between(Instant.EPOCH, readyAt)}_$id"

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

    private companion object {
        val CURSOR = Regex("([0-9]{1,18})_([0-9a-f-]{36})")
    }
}
