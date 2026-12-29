package foundry.application.audio

import foundry.application.provider.SourceMode
import foundry.domainlayer.asset.domain.model.RightsStatus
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

/** 시각은 모두 DB 서버 기준이다. */
interface AudioTrackStore {
    /** 이 채널의 확정한 음성 파일이 아니거나 이미 등록한 파일이면 null. */
    fun insert(id: UUID, channelId: UUID, track: NewAudioTrack): AudioTrack?

    fun isRegistered(channelId: UUID, assetId: UUID): Boolean

    /** 트랙이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(trackId: UUID, userId: UUID): AudioTrack?

    /** 채널의 트랙을 [after] 다음부터 [limit] 개까지. [after] 가 null 이면 처음부터, [kind] 가 null 이면 모든 종류다. */
    fun findByChannel(channelId: UUID, kind: AudioTrackKind?, after: TrackPosition?, limit: Int): List<AudioTrack>

    /** 트랙의 파일을 트랜잭션이 끝날 때까지 잠그고 읽는다. 이 채널의 트랙이 아니면 null. */
    fun lock(channelId: UUID, trackId: UUID): AudioTrack?

    /** 이 채널의 확정한 이미지이고 시험용(MOCK) 이 아니면 true. */
    fun isEvidence(channelId: UUID, assetId: UUID): Boolean

    /**
     * 다음 권리 기록을 넣는다. [lock] 으로 읽은 [track] 만 받는다. 이미 지난 만료 시각이면 아무것도 쓰지 않고 null.
     */
    fun appendRights(track: AudioTrack, rights: NewRights, actorId: UUID): AudioTrack?

    /** 지금 쓸 수 있는 권리가 확인된 트랙. */
    fun findUsable(channelId: UUID, kind: AudioTrackKind): List<AudioTrack>
}
