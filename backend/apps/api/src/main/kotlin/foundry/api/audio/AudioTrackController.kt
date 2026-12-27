package foundry.api.audio

import foundry.api.IntegerField
import foundry.api.TextField
import foundry.api.UUID_TEXT
import foundry.api.idempotencyKey
import foundry.api.invalid
import foundry.api.parseLimit
import foundry.api.parseUuid
import foundry.api.readTextFields
import foundry.api.toResponseEntity
import foundry.api.traceId
import foundry.application.MULTI_LINE_TEXT
import foundry.application.ONE_LINE_TEXT
import foundry.application.asset.RightsStatus
import foundry.application.audio.AudioTrack
import foundry.application.audio.AudioTrackKind
import foundry.application.audio.AudioTrackService
import foundry.application.audio.EffectPurpose
import foundry.application.audio.MOOD
import foundry.application.audio.MOOD_MAX_LENGTH
import foundry.application.audio.NewAudioTrack
import foundry.application.audio.NewRights
import foundry.application.audio.RightsDecision
import foundry.application.audio.RightsRecord
import foundry.application.audio.TrackPosition
import foundry.application.auth.Session
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.StoredResponse
import foundry.application.idempotency.requestHash
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.UUID

private val ASSET_ID = TextField("assetId", 36..36, UUID_TEXT)
private val KIND = TextField("kind", 1..8, Regex(AudioTrackKind.entries.joinToString("|")))
private val TITLE = TextField("title", 1..100, ONE_LINE_TEXT)
private val MOOD_NAME = TextField("mood", 1..MOOD_MAX_LENGTH, MOOD, required = false)
private val BPM = IntegerField("bpm", 20L..300L, required = false)
private val LOUDNESS_LUFS = IntegerField("loudnessLufs", -70L..0L, required = false)
private val EFFECT_PURPOSE =
    TextField("effectPurpose", 1..16, Regex(EffectPurpose.entries.joinToString("|")), required = false)

private val DECISION = TextField("decision", 1..16, Regex(RightsDecision.entries.joinToString("|")))
private val LICENSE_NAME = TextField("licenseName", 1..100, ONE_LINE_TEXT, required = false)
private val SOURCE = TextField("source", 1..500, ONE_LINE_TEXT, required = false)
private val ATTRIBUTION_TEXT = TextField("attributionText", 1..300, ONE_LINE_TEXT, required = false)
private val EVIDENCE_ASSET_ID = TextField("evidenceAssetId", 36..36, UUID_TEXT, required = false)

/** `contracts/openapi.yaml` 의 `UtcInstant`. `Instant.parse` 는 `+09:00` 도 받으므로 모양을 먼저 본다. */
private val EXPIRES_AT = TextField(
    "expiresAt",
    20..30,
    Regex("""[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\.[0-9]{1,9})?Z"""),
    required = false,
)
private val NOTE = TextField("note", 1..500, MULTI_LINE_TEXT, required = false)

class AudioTrackResponse(
    val trackId: UUID,
    val channelId: UUID,
    val assetId: UUID,
    val kind: AudioTrackKind,
    val title: String,
    val mood: String?,
    val bpm: Int?,
    val loudnessLufs: Int?,
    val effectPurpose: EffectPurpose?,
    val durationMs: Int,
    val rightsStatus: RightsStatus,
    val rights: RightsResponse?,
    val createdAt: Instant,
)

class RightsResponse(
    val decision: RightsDecision,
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

class AudioTrackPageResponse(val items: List<AudioTrackResponse>, val nextCursor: String?)

@RestController
@Profile("api")
class AudioTrackController(private val tracks: AudioTrackService, private val json: JsonMapper) {
    @PostMapping("/api/v1/channels/{channelId}/audio-tracks", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val channel = parseUuid("channelId", channelId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(ASSET_ID, KIND, TITLE, MOOD_NAME, BPM, LOUDNESS_LUFS, EFFECT_PURPOSE)
        val track = NewAudioTrack(
            assetId = UUID.fromString(body.getValue("assetId")),
            kind = AudioTrackKind.valueOf(body.getValue("kind")),
            title = body.getValue("title"),
            mood = body["mood"],
            bpm = body["bpm"]?.toInt(),
            loudnessLufs = body["loudnessLufs"]?.toInt(),
            effectPurpose = body["effectPurpose"]?.let(EffectPurpose::valueOf),
        )
        return tracks.register(
            session.actor,
            channel,
            track,
            IdempotentRequest("createAudioTrack", key, requestHash("POST", "/api/v1/channels/$channel/audio-tracks", body)),
            request.traceId,
        ) {
            StoredResponse(HttpStatus.CREATED.value(), it.toJson(), location = "/api/v1/audio-tracks/${it.id}")
        }.toResponseEntity()
    }

    @GetMapping("/api/v1/channels/{channelId}/audio-tracks")
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        @RequestParam(required = false) kind: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): AudioTrackPageResponse {
        val page = tracks.list(
            session.actor,
            parseUuid("channelId", channelId),
            kind?.let(::parseKind),
            cursor?.let(::parseCursor),
            parseLimit(limit),
        )
        return AudioTrackPageResponse(page.items.map { it.toResponse() }, page.next?.toCursor())
    }

    @GetMapping("/api/v1/audio-tracks/{trackId}")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable trackId: String): AudioTrackResponse =
        tracks.get(session.actor, parseUuid("trackId", trackId)).toResponse()

    @PostMapping("/api/v1/audio-tracks/{trackId}/rights", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun confirmRights(
        @AuthenticationPrincipal session: Session,
        @PathVariable trackId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val track = parseUuid("trackId", trackId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(
            DECISION, LICENSE_NAME, SOURCE, ATTRIBUTION_TEXT, EVIDENCE_ASSET_ID, EXPIRES_AT, NOTE,
        )
        val rights = NewRights(
            decision = RightsDecision.valueOf(body.getValue("decision")),
            licenseName = body["licenseName"],
            source = body["source"],
            attributionText = body["attributionText"],
            evidenceAssetId = body["evidenceAssetId"]?.let(UUID::fromString),
            expiresAt = body["expiresAt"]?.let(::parseExpiry),
            note = body["note"],
        )
        val hash = requestHash("POST", "/api/v1/audio-tracks/$track/rights", body)
        return tracks.confirmRights(
            session.actor,
            track,
            rights,
            IdempotentRequest("confirmAudioTrackRights", key, hash),
            request.traceId,
        ) { StoredResponse(HttpStatus.CREATED.value(), it.toJson()) }.toResponseEntity()
    }

    /** 모양은 맞지만 달력에 없는 날(2월 30일)이 남는다. */
    private fun parseExpiry(value: String): Instant = try {
        Instant.parse(value)
    } catch (_: DateTimeParseException) {
        invalid("/expiresAt", "없는 날짜입니다")
    }

    private fun parseKind(value: String): AudioTrackKind =
        AudioTrackKind.entries.find { it.name == value } ?: invalid("kind", "모르는 종류입니다")

    private fun parseCursor(value: String): TrackPosition {
        val (micros, id) = CURSOR.matchEntire(value)?.destructured ?: invalid("cursor", "앞 응답의 nextCursor 여야 합니다")
        return TrackPosition(Instant.EPOCH.plus(micros.toLong(), ChronoUnit.MICROS), parseUuid("cursor", id))
    }

    /** DB 시각은 마이크로초까지라 잃는 값이 없다. */
    private fun TrackPosition.toCursor() = "${ChronoUnit.MICROS.between(Instant.EPOCH, createdAt)}_$id"

    private fun AudioTrack.toJson(): String = json.writeValueAsString(toResponse())

    private fun AudioTrack.toResponse() = AudioTrackResponse(
        trackId = id,
        channelId = channelId,
        assetId = assetId,
        kind = kind,
        title = title,
        mood = mood,
        bpm = bpm,
        loudnessLufs = loudnessLufs,
        effectPurpose = effectPurpose,
        durationMs = durationMs,
        rightsStatus = rightsStatus,
        rights = rights?.toResponse(),
        createdAt = createdAt,
    )

    private fun RightsRecord.toResponse() = RightsResponse(
        decision = decision,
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

    private companion object {
        val CURSOR = Regex("([0-9]{1,18})_([0-9a-f-]{36})")
    }
}
