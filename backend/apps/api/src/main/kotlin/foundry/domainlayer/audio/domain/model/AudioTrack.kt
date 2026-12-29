package foundry.domainlayer.audio.domain.model

import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import java.time.Instant
import java.util.UUID

enum class AudioTrackKind { MUSIC, EFFECT }

/** 효과음을 쓰는 자리. 장면 전환과 강조 지점이다. */
enum class EffectPurpose { TRANSITION, EMPHASIS }

enum class RightsDecision { CLEARED, NOT_PUBLISHABLE }

/** 등록한 음악이나 효과음. 등록한 값은 바뀌지 않고 권리 확인 기록만 쌓인다(ADR-044). */
class AudioTrack(
    val id: UUID,
    val channelId: UUID,
    val assetId: UUID,
    val kind: AudioTrackKind,
    val title: String,
    /** [mood] 와 [bpm], [loudnessLufs] 는 음악, [effectPurpose] 는 효과음에만 있다. */
    val mood: String?,
    val bpm: Int?,
    val loudnessLufs: Int?,
    val effectPurpose: EffectPurpose?,
    val durationMs: Int,
    val sourceMode: SourceMode,
    val createdAt: Instant,
    /** 마지막 기록. 아직 확인하지 않았으면 null. */
    val rights: RightsRecord?,
) {
    /** `assets.rights_status` 와 달리 만료를 반영한다. */
    val rightsStatus: RightsStatus
        get() = when (rights.blockReason()) {
            null -> RightsStatus.CLEARED
            RightsBlockReason.NOT_PUBLISHABLE -> RightsStatus.NOT_PUBLISHABLE
            RightsBlockReason.UNCONFIRMED, RightsBlockReason.EXPIRED -> RightsStatus.REVIEW_REQUIRED
        }
}

/** 권리를 확인한 기록 하나. 트랙에서 [seq] 가 가장 큰 것이 유효하다. */
class RightsRecord(
    val id: UUID,
    val seq: Int,
    val decision: RightsDecision,
    val licenseName: String?,
    val source: String?,
    /** 설명란에 적어야 하는 문구. 표시 의무가 없으면 null. */
    val attributionText: String?,
    val evidenceAssetId: UUID?,
    /** 이 시각부터 만료다. 기한이 없으면 null. */
    val expiresAt: Instant?,
    val note: String?,
    val confirmedBy: UUID,
    val confirmedAt: Instant,
    /** 읽은 때의 DB 시각이나, 조회가 받은 더 늦은 시각으로 만료됐다. */
    val expired: Boolean,
)

class NewAudioTrack(
    val assetId: UUID,
    val kind: AudioTrackKind,
    val title: String,
    val mood: String? = null,
    val bpm: Int? = null,
    val loudnessLufs: Int? = null,
    val effectPurpose: EffectPurpose? = null,
)

class NewRights(
    val decision: RightsDecision,
    val licenseName: String? = null,
    val source: String? = null,
    val attributionText: String? = null,
    val evidenceAssetId: UUID? = null,
    val expiresAt: Instant? = null,
    val note: String? = null,
)

/** 목록에서의 자리. 최근에 등록한 것이 앞이고, 같은 시각은 ID 로 가른다. */
class TrackPosition(val createdAt: Instant, val id: UUID)
