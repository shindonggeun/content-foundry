package foundry.domainlayer.audio.application.service

import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.audio.application.port.out.AudioTrackStore
import foundry.domainlayer.audio.domain.model.AudioTrack
import foundry.domainlayer.audio.domain.model.AudioTrackKind
import foundry.domainlayer.audio.domain.model.EFFECT_MAX_MS
import foundry.domainlayer.audio.domain.model.NewAudioTrack
import foundry.domainlayer.audio.domain.model.NewRights
import foundry.domainlayer.audio.domain.model.RightsDecision
import foundry.domainlayer.audio.domain.model.TrackPosition
import foundry.domainlayer.audio.domain.model.problems
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class AudioTrackPage(val items: List<AudioTrack>, val next: TrackPosition?)

@Service
class AudioTrackService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val tracks: AudioTrackStore,
    private val assets: AssetStore,
    private val audit: AuditStore,
) {
    /** 확정한 음성 파일을 음악이나 효과음으로 등록한다. 권리를 확인하기 전에는 계획이 고르지 않는다. */
    @Transactional
    fun register(
        actor: Actor,
        channelId: UUID,
        track: NewAudioTrack,
        request: IdempotentRequest,
        traceId: String,
        respond: (AudioTrack) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.IMPORT_ASSET)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            track.problems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
            val created = tracks.insert(UUID.randomUUID(), channelId, track) ?: unprocessable(
                "assetId",
                when {
                    tracks.isRegistered(channelId, track.assetId) -> "이미 등록한 파일입니다"
                    tracks.isNarration(channelId, track.assetId) -> "앱이 만든 줄 음성은 음악이나 효과음으로 등록할 수 없습니다"
                    // 다른 채널의 파일은 없는 파일과 같은 이유로 답한다(ADR-020)
                    else -> "이 채널의 확정한 음성 파일이 아닙니다"
                },
            )
            if (created.kind == AudioTrackKind.EFFECT && created.durationMs > EFFECT_MAX_MS) {
                unprocessable("assetId", "효과음은 ${EFFECT_MAX_MS}ms 까지입니다")
            }
            audit.record(AuditEvent(actor.userId, channelId, "AUDIO_TRACK_REGISTERED", "AUDIO_TRACK", created.id, traceId))
            respond(created)
        }
    }

    fun get(actor: Actor, trackId: UUID): AudioTrack =
        tracks.findByMember(trackId, actor.userId) ?: throw ResourceNotFoundException()

    fun list(actor: Actor, channelId: UUID, kind: AudioTrackKind?, after: TrackPosition?, limit: Int): AudioTrackPage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = tracks.findByChannel(channelId, kind, after, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return AudioTrackPage(items, last?.let { TrackPosition(it.createdAt, it.id) })
    }

    /** 권리 기록을 더한다. 철회와 기한 연장도 새 기록이고, 마지막 기록만 유효하다. */
    @Transactional
    fun confirmRights(
        actor: Actor,
        trackId: UUID,
        rights: NewRights,
        request: IdempotentRequest,
        traceId: String,
        respond: (AudioTrack) -> StoredResponse,
    ): StoredResponse {
        val channelId = tracks.findByMember(trackId, actor.userId)?.channelId ?: throw ResourceNotFoundException()
        access.require(actor, channelId, ChannelAction.CONFIRM_RIGHTS)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            rights.problems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
            val track = tracks.lock(channelId, trackId) ?: throw ResourceNotFoundException()
            if (track.sourceMode == SourceMode.MOCK && rights.decision == RightsDecision.CLEARED) {
                unprocessable("decision", "MOCK 파일은 공개할 수 없습니다")
            }
            if (rights.evidenceAssetId?.let { tracks.isEvidence(channelId, it) } == false) {
                unprocessable("evidenceAssetId", "이 채널의 확정한 실제 이미지가 아닙니다")
            }
            val updated = tracks.appendRights(track, rights, actor.userId)
                ?: unprocessable("expiresAt", "지금보다 뒤여야 합니다")
            // 렌더 입력이 파일의 권리 상태를 읽는다
            assets.recordRights(track.assetId, RightsStatus.valueOf(rights.decision.name))
            val recordId = checkNotNull(updated.rights).id
            audit.record(
                AuditEvent(actor.userId, channelId, "AUDIO_TRACK_RIGHTS_RECORDED", "AUDIO_TRACK_RIGHTS", recordId, traceId),
            )
            respond(updated)
        }
    }

    private fun unprocessable(name: String, reason: String): Nothing =
        throw UnprocessableRequestException(mapOf(name to reason))
}
