package foundry.domainlayer.speech.application.service

import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.speech.application.port.out.NarrationAudioReader
import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.domain.model.NarrationTiming
import foundry.domainlayer.speech.domain.model.NarrationTimingRejectedException
import foundry.domainlayer.speech.domain.model.timeNarration
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import java.util.UUID

/** 트랙의 줄 음성 길이로 자막과 장면의 시각을 정한다. 서버 안에서만 부르며 채널 권한을 확인하지 않는다(#51). */
@Service
class NarrationTimingService(
    private val approvals: ScriptApprovals,
    private val tracks: NarrationTrackStore,
    private val audios: NarrationAudioReader,
) {
    /**
     * 콘텐츠를 잠그지 않아 읽은 뒤에 승인이 바뀔 수 있다. 렌더를 시작하는 쪽이 그때 다시 확인한다.
     *
     * @throws ResourceNotFoundException 이 채널의 트랙이 아니다
     * @throws ApprovalStaleException 트랙을 만든 승인이 지금 유효한 승인이 아니다
     * @throws NarrationTimingRejectedException 음성이 없는 줄이 있거나 렌더가 거절할 시각이다
     */
    fun time(channelId: UUID, trackId: UUID): NarrationTiming {
        val track = tracks.find(channelId, trackId) ?: throw ResourceNotFoundException()
        if (approvals.findEffective(channelId, track.revisionId)?.id != track.scriptApprovalId) throw ApprovalStaleException()
        val lineKeys = track.lines.mapTo(mutableSetOf()) { it.lineKey }
        return timeNarration(track, audios.findSceneDurations(channelId, track.revisionId), audios.findAudios(channelId, lineKeys))
    }
}
