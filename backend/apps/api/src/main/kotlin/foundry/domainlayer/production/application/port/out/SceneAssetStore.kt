package foundry.domainlayer.production.application.port.out

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.SceneAssetJob
import foundry.domainlayer.production.domain.model.SceneStep
import java.util.UUID

/** 제작의 장면마다 앱이 만든 그림과 영상. 지우거나 바꾸지 않는다. */
interface SceneAssetStore {
    fun exists(production: Production, sceneId: UUID, step: SceneStep): Boolean

    /** 이 제작에서 결과가 있는 단계를 장면 ID 로 찾는다. 하나도 없는 장면은 없다. */
    fun findSteps(production: Production): Map<UUID, Set<SceneStep>>

    /** 이 제작에서 만든 영상의 파일 ID 를 장면 ID 로 찾는다. 만들지 않은 장면은 없다. */
    fun findVideos(production: Production): Map<UUID, UUID>

    /**
     * [job] 의 작업이 만든 결과를 적는다. 파일은 [SceneAssetJob.assetId] 이고 `assets` 행을 먼저 넣어야 한다.
     * 이미 결과가 있거나 이 제작과 장면의 작업이 아니면 제약 위반이다.
     */
    fun insert(production: Production, job: SceneAssetJob, width: Int, height: Int)

    /** 이 제작에서 장면을 자동으로 다시 만들기로 한 적이 있는지. 그림과 영상을 함께 센다. */
    fun isRegenerated(production: Production, sceneId: UUID): Boolean

    /** [isRegenerated] 인 장면의 ID 모두. */
    fun findRegenerated(production: Production): Set<UUID>

    /** [job] 을 자동으로 다시 만든다고 적는다. 장면마다 한 번이고 두 번째는 제약 위반이다. */
    fun insertRegeneration(production: Production, job: SceneAssetJob)
}
