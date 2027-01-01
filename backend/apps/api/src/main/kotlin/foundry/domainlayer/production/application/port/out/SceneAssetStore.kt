package foundry.domainlayer.production.application.port.out

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.SceneAssetJob
import foundry.domainlayer.production.domain.model.SceneStep
import java.util.UUID

/**
 * 제작의 장면마다 앱이 만든 그림과 영상. 지우거나 바꾸지 않는다. [findSteps] 와 [findVideos] 는 앞 제작에서 가져다 쓰는 영상([insertReuses])도
 * 이 제작의 결과로 답하므로 읽는 쪽은 둘을 구별하지 않는다.
 */
interface SceneAssetStore {
    /**
     * 이 제작의 작업이 만든 결과를 이미 적었는지. 가져다 쓰는 영상은 세지 않는다. 그런 장면에도 작업이 들어왔으면 이전 앱이 넣은 것이라 결과를
     * 남겨야 한다.
     */
    fun exists(production: Production, sceneId: UUID, step: SceneStep): Boolean

    /** 이 제작에서 결과가 있는 단계를 장면 ID 로 찾는다. 하나도 없는 장면은 없다. */
    fun findSteps(production: Production): Map<UUID, Set<SceneStep>>

    /** 이 제작에 쓸 영상의 파일 ID 를 장면 ID 로 찾는다. 만들지도 다시 쓰지도 않은 장면은 없다. */
    fun findVideos(production: Production): Map<UUID, UUID>

    /**
     * [job] 의 작업이 만든 결과를 적는다. 파일은 [SceneAssetJob.assetId] 이고 `assets` 행을 먼저 넣어야 한다.
     * 이미 결과가 있거나 이 제작과 장면의 작업이 아니면 제약 위반이다.
     */
    fun insert(production: Production, job: SceneAssetJob, width: Int, height: Int)

    /**
     * 앞 제작의 [findVideos] 에서 고른 [videos] 를 [production] 이 그대로 쓴다고 적는다. 앞 제작도 다시 쓴 것이면 처음 만든 결과를 가리킨다.
     * [production] 이 이미 만든 장면이거나, 확인한 내용이 다른 제작의 영상이면 제약 위반이다.
     */
    fun insertReuses(production: Production, videos: Map<UUID, UUID>)

    /** 이 제작에서 장면을 자동으로 다시 만들기로 한 적이 있는지. 그림과 영상을 함께 센다. */
    fun isRegenerated(production: Production, sceneId: UUID): Boolean

    /** [isRegenerated] 인 장면의 ID 모두. */
    fun findRegenerated(production: Production): Set<UUID>

    /** [job] 을 자동으로 다시 만든다고 적는다. 장면마다 한 번이고 두 번째는 제약 위반이다. */
    fun insertRegeneration(production: Production, job: SceneAssetJob)
}
