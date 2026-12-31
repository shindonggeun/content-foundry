package foundry.domainlayer.render.domain.model

import foundry.domainlayer.production.domain.model.ProductionScene
import java.util.UUID

/** 완성본의 장면에 쓸 영상. 없으면 [assetId] 가 null 이다. [made] 면 사람이 연결하지 않고 앱이 만든 것이다. */
data class SceneVideo(val sceneNo: Int, val assetId: UUID?, val made: Boolean = false)

/**
 * 장면마다 완성본에 쓸 영상. 연결한 영상이 언제나 먼저다. [generated] 는 이 제작에서 앱이 만든 영상의 파일 ID 를 장면 ID 로 찾는 것이고,
 * 소리를 쓰지 않으므로 앱이 만든 음성을 쓰는 제작([narrated])의 연결하지 않은 장면에만 들어간다.
 *
 * 합성이 넣는 것과 완성한 뒤 바뀌었는지 보는 것이 이 규칙 하나를 쓴다. 다르면 바뀌지 않은 완성본을 막거나 바뀐 것을 놓친다.
 */
fun sceneVideos(scenes: List<ProductionScene>, generated: Map<UUID, UUID>, narrated: Boolean): List<SceneVideo> = scenes.map {
    val made = if (it.clip == null && narrated) generated[it.id] else null
    SceneVideo(it.seq, it.clip?.assetId ?: made, made != null)
}
