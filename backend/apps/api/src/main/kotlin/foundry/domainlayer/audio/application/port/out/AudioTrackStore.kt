package foundry.domainlayer.audio.application.port.out

import foundry.domainlayer.audio.domain.model.AudioTrack
import foundry.domainlayer.audio.domain.model.AudioTrackKind
import foundry.domainlayer.audio.domain.model.NewAudioTrack
import foundry.domainlayer.audio.domain.model.NewRights
import foundry.domainlayer.audio.domain.model.TrackPosition
import java.util.UUID

/** 시각은 모두 DB 서버 기준이다. */
interface AudioTrackStore {
    /** 이 채널의 확정한 음성 파일이 아니거나, 이미 등록했거나, 줄 음성의 파일이면 null. */
    fun insert(id: UUID, channelId: UUID, track: NewAudioTrack): AudioTrack?

    fun isRegistered(channelId: UUID, assetId: UUID): Boolean

    /** 앱이 만든 줄 음성의 파일인가. */
    fun isNarration(channelId: UUID, assetId: UUID): Boolean

    /** 트랙이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(trackId: UUID, userId: UUID): AudioTrack?

    /** 채널의 트랙을 [after] 다음부터 [limit] 개까지. [after] 가 null 이면 처음부터, [kind] 가 null 이면 모든 종류다. */
    fun findByChannel(channelId: UUID, kind: AudioTrackKind?, after: TrackPosition?, limit: Int): List<AudioTrack>

    /** 트랙의 파일을 트랜잭션이 끝날 때까지 잠그고 읽는다. 이 채널의 트랙이 아니면 null. */
    fun lock(channelId: UUID, trackId: UUID): AudioTrack?

    /** 이 채널의 확정한 이미지이고 시험용(MOCK) 이 아니면 true. 트랜잭션이 끝날 때까지 지울 수 없게 잠근다. */
    fun isEvidence(channelId: UUID, assetId: UUID): Boolean

    /**
     * 다음 권리 기록을 넣는다. [lock] 으로 읽은 [track] 만 받는다. 이미 지난 만료 시각이면 아무것도 쓰지 않고 null.
     */
    fun appendRights(track: AudioTrack, rights: NewRights, actorId: UUID): AudioTrack?

    /** 지금 쓸 수 있는 권리가 확인된 트랙. */
    fun findUsable(channelId: UUID, kind: AudioTrackKind): List<AudioTrack>
}
