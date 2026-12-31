package foundry.domainlayer.speech.application.service

import foundry.domainlayer.speech.application.port.out.NarrationAudioReader
import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.domain.model.CommercialBlock
import foundry.domainlayer.speech.domain.model.commercialBlocks
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * 트랙의 음성을 최종 영상에 쓸 수 있는지. 최종 영상 승인이 아직 없어 부르는 곳이 없다(#51).
 * speech 가 참조하는 도메인(content, asset, channel 등)에서 부르면 순환이 된다. 렌더나 publishing 쪽에서 부른다.
 */
@Service
class NarrationCommercialUse(private val tracks: NarrationTrackStore, private val audios: NarrationAudioReader) {
    /**
     * 막는 줄 모두. 비어 있어야 통과다. 파일의 권리는 바뀔 수 있으므로 결과를 저장해 두지 않고 승인할 때 부른다.
     * 트랙의 대본 승인이 유효한지, 음원으로 등록해 확인한 권리의 기한이 지났는지는 보지 않는다. 부르는 쪽이 함께 확인한다.
     *
     * @throws ResourceNotFoundException 이 채널의 트랙이 아니다
     */
    fun findBlocks(channelId: UUID, trackId: UUID): List<CommercialBlock> {
        val track = tracks.find(channelId, trackId) ?: throw ResourceNotFoundException()
        return commercialBlocks(track, audios.findAudios(channelId, track.lines.mapTo(mutableSetOf()) { it.lineKey }))
    }
}
