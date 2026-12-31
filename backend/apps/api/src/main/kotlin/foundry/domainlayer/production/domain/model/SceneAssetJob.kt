package foundry.domainlayer.production.domain.model

import foundry.domainlayer.asset.domain.model.ImportFormat
import java.util.UUID

/** 장면 하나에서 만드는 것. [VIDEO] 는 같은 장면의 [IMAGE] 결과에서 시작한다. */
enum class SceneStep(val format: ImportFormat) { IMAGE(ImportFormat.PNG), VIDEO(ImportFormat.MP4) }

/** 장면 작업이 `last_error_code` 에 적고 접수가 다시 읽는 이유. */
object SceneFailure {
    /** 공급사가 실패로 끝냈다. 결과가 없다. */
    const val GENERATION_FAILED = "SCENE_GENERATION_FAILED"

    /** 결과를 받았지만 쓸 수 없다. 같은 작업을 다시 내면 같은 결과를 다시 받는다. */
    const val RESULT_UNUSABLE = "SCENE_RESULT_UNUSABLE"

    /** 파일은 저장했고 행을 적지 못했다. 다음 차례가 그 파일을 쓴다. */
    const val NOT_SAVED = "SCENE_NOT_SAVED"

    /** 저장한 파일을 쓸 수 없다. 모든 차례가 같은 자리를 쓰므로 다시 만들어도 풀리지 않는다. */
    const val FILE_UNREADABLE = "SCENE_FILE_UNREADABLE"

    /** 그림은 만들었지만 그 파일이 저장소에 없다. 만든 그림은 다시 만들지 않으므로 영상 작업을 새로 내도 같다. */
    const val IMAGE_MISSING = "SCENE_IMAGE_MISSING"
}

/** 그림과 영상에 요청하는 크기. */
const val SCENE_WIDTH = 720
const val SCENE_HEIGHT = 1280

/**
 * 제작의 장면 하나에서 [step] 하나를 만드는 작업의 입력. 멈춘 작업을 다시 접수하면 [round] 가 1씩 오른다.
 * [accountId] 는 접수할 때 정한 예산 계정이다. [sceneMs] 는 접수할 때 음성이 정한 장면의 길이다. 승인한 길이와 다를 수 있고,
 * 완성본이 이보다 짧은 영상을 거절한다. 제작이 확인한 줄 계획으로 계산해 한 제작의 모든 차례가 같아야 한다. 파일 ID 에 들어가지
 * 않아, 다르면 다음 차례가 앞의 짧은 파일을 찾는다.
 */
data class SceneAssetJob(
    val productionId: UUID, val sceneId: UUID, val step: SceneStep, val round: Int, val accountId: UUID,
    val sceneMs: Int,
) {
    /** 같은 장면과 단계의 같은 차례는 언제나 같은 작업이다. */
    val id: UUID get() = sceneAssetJobId(productionId, sceneId, step, round)

    /** 차례와 상관없이 같은 파일이다. 뒤 작업이 앞 작업이 저장만 하고 멈춘 파일을 찾는다. */
    val assetId: UUID get() = sceneAssetId(productionId, sceneId, step)

    val next: SceneAssetJob get() = copy(round = round + 1)

    fun toInput(): Map<String, String> = mapOf(
        "productionId" to "$productionId", "sceneId" to "$sceneId", "step" to step.name, "round" to "$round",
        "accountId" to "$accountId", "sceneMs" to "$sceneMs",
    )

    companion object {
        /** [toInput] 이 만든 값이 아니면 null. */
        fun parse(input: Map<String, String>): SceneAssetJob? {
            return SceneAssetJob(
                productionId = input.uuid("productionId") ?: return null,
                sceneId = input.uuid("sceneId") ?: return null,
                step = SceneStep.entries.find { it.name == input["step"] } ?: return null,
                round = input.positive("round") ?: return null,
                accountId = input.uuid("accountId") ?: return null,
                sceneMs = input.positive("sceneMs") ?: return null,
            )
        }
    }
}

/** [round] 는 1부터 센다. */
fun sceneAssetJobId(productionId: UUID, sceneId: UUID, step: SceneStep, round: Int): UUID =
    UUID.nameUUIDFromBytes("scene-asset-job-v1:$productionId:$sceneId:$step:$round".toByteArray())

/** 제작의 장면마다 단계 하나에 파일 하나다. */
fun sceneAssetId(productionId: UUID, sceneId: UUID, step: SceneStep): UUID =
    UUID.nameUUIDFromBytes("scene-asset-v1:$productionId:$sceneId:$step".toByteArray())
