package foundry.domainlayer.speech.application.port.out

import foundry.domainlayer.speech.domain.model.NarrationScene
import foundry.domainlayer.speech.domain.model.NarrationTrack
import java.util.UUID

/** 저장한 트랙과 줄은 바뀌지 않는다. */
interface NarrationTrackStore {
    /** revision 의 장면을 순서대로. 이 채널의 revision 이 아니면 비어 있다. */
    fun findScenes(channelId: UUID, revisionId: UUID): List<NarrationScene>

    /** 트랙과 줄을 넣고 그 ID 를 돌려준다. `inputHash` 가 같은 트랙이 이미 있으면 넣지 않고 있는 것의 ID 를 돌려준다. */
    fun insertOrFind(channelId: UUID, track: NarrationTrack): UUID

    /** [inputHash] 가 같은 트랙의 ID. 이 채널에 없으면 null. */
    fun findId(channelId: UUID, inputHash: String): UUID?

    /** 대본 승인 하나로 저장한 트랙의 ID 모두. */
    fun findIds(channelId: UUID, revisionId: UUID, scriptApprovalId: UUID): List<UUID>

    /** 줄까지 읽는다. 이 채널의 트랙이 아니면 null. */
    fun find(channelId: UUID, trackId: UUID): NarrationTrack?
}
