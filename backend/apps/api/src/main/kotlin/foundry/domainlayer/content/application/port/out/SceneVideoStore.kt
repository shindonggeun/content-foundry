package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.content.domain.model.RevisionSceneVideos
import foundry.domainlayer.content.domain.model.SceneVideo
import java.util.UUID

interface SceneVideoStore {
    /** 현재 revision, 버전과 영상 연결을 같은 스냅샷에서 읽는다. 장면은 자리 순서다. */
    fun findCurrentByMember(revisionId: UUID, userId: UUID): RevisionSceneVideos?

    /** 다른 채널의 파일은 없는 파일과 같다. */
    fun findAsset(channelId: UUID, assetId: UUID): SceneVideoAsset?

    /** 콘텐츠를 잠근 트랜잭션에서 보관 여부를 확인하고 채널의 보관 변경과 직렬화한다. */
    fun requireActiveTarget(channelId: UUID, contentId: UUID)

    /** 콘텐츠를 잠근 뒤 현재 revision의 장면에만 쓴다. */
    fun save(channelId: UUID, sceneId: UUID, video: SceneVideo)

    /** 콘텐츠를 잠근 뒤 현재 revision의 장면 연결만 지운다. */
    fun delete(channelId: UUID, sceneId: UUID)
}

class SceneVideoAsset(val readyVideo: Boolean, val durationMs: Int?)
