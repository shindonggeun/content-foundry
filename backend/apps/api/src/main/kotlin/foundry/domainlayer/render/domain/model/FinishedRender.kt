package foundry.domainlayer.render.domain.model

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.provider.domain.model.SourceMode
import java.time.Instant
import java.util.UUID

/** 제작의 완성본과 그 파일. 만든 뒤에는 바뀌지 않는다. */
class FinishedRender(
    val id: UUID,
    val channelId: UUID,
    val productionId: UUID,
    val assetId: UUID,
    val sha256: String,
    val sizeBytes: Long,
    val durationMs: Int,
    /** 모의 파일이 하나라도 들어갔다. */
    val mock: Boolean,
    val timelineSha256: String,
    /** 합성에 쓴 소리 계획. null 이면 쓰지 않았다. 기록에 있는 값이 ID 의 모양이 아니어도 그대로 둔다. */
    val soundPlanId: String?,
    /** 합성에 쓴 파일. 비어 있지 않다. null 이면 기록을 읽을 수 없어 무엇이 들었는지 모른다. */
    val inputIds: Set<UUID>?,
    val createdAt: Instant,
)

/**
 * 완성본을 승인할 수 없는 이유 하나. 든 파일의 문제와, 부르는 쪽이 따로 찾은 음성의 문제를 함께 담는다.
 * [sceneNo] 는 1부터 센 장면 번호고 null 이면 완성본 전체의 문제다. [reason] 은 화면에 그대로 나온다.
 */
data class RenderBlock(val sceneNo: Int?, val reason: String)

/**
 * [render] 에 든 파일 때문에 승인할 수 없는 이유 모두. 완성본 전체의 문제가 앞이고 나머지는 장면 순서다. 모르는 것은 막는다.
 *
 * [files] 는 [FinishedRender.inputIds] 의 지금 값이고 찾지 못한 것은 빠져 있다. 완성한 뒤 장면의 영상을 바꿀 수 있으므로 [scenes] 의
 * 연결로 권리를 판정하지 않는다. 연결은 장면 번호를 알리고 바뀌었는지 볼 때만 쓴다.
 */
fun renderBlocks(render: FinishedRender, scenes: List<ProductionScene>, files: List<RenderInput>): List<RenderBlock> {
    val problems = mutableListOf<RenderBlock>()
    if (render.mock) problems += RenderBlock(null, "시험용 파일로 만든 완성본입니다. 실제 영상으로 바꾼 뒤 1차 확인부터 다시 하세요")
    // 음원의 권리와 만료를 여기서 확인하기 전까지 모두 막는다. 소리가 하나도 없는 계획도 있다
    if (render.soundPlanId != null) {
        problems += RenderBlock(null, "소리 계획을 적용한 완성본입니다. 2차 확인에서 음악과 효과음의 이용 권리를 확인하는 기능이 아직 없어 승인할 수 없습니다")
    }
    val inputs = render.inputIds ?: return problems +
        RenderBlock(null, "완성본에 어떤 파일을 썼는지 확인할 수 없습니다. 장면 영상을 다시 가져와 연결한 뒤 1차 확인부터 다시 하세요")

    val clips = scenes.map { it.clip?.assetId }
    val found = files.associateBy { it.assetId }
    // 음성과 음원은 장면에 연결하지 않는다. 찾지 못한 파일은 종류를 몰라 아래에서 따로 알린다
    val videos = inputs.filter { found[it]?.kind == AssetKind.VIDEO }
    if (clips.any { it !in inputs } || !clips.containsAll(videos)) {
        problems += RenderBlock(null, "완성한 뒤 장면 영상이 바뀌었습니다. 지금 영상으로 완성본을 다시 만들도록 1차 확인부터 다시 하세요")
    }
    for (id in inputs) {
        val reason = fileProblem(found[id]) ?: continue
        val linked = scenes.filter { it.clip?.assetId == id }.map { it.seq }
        linked.ifEmpty { listOf(null) }.mapTo(problems) { RenderBlock(it, reason) }
    }
    // 장면에 없는 파일 여럿이 같은 이유면 한 번만 알린다
    return problems.distinct().sortedBy { it.sceneNo }
}

private fun fileProblem(file: RenderInput?): String? = when {
    file == null -> "완성본에 쓴 파일을 찾을 수 없습니다. 장면 영상을 확인한 뒤 1차 확인부터 다시 하세요"
    file.sourceMode == SourceMode.MOCK -> "시험용으로 만든 파일을 썼습니다. 실제 영상으로 바꾼 뒤 1차 확인부터 다시 하세요"
    else -> when (file.rightsStatus) {
        RightsStatus.CLEARED -> null
        RightsStatus.REVIEW_REQUIRED -> "완성본에 쓴 파일의 이용 권리를 아직 확인하지 않았습니다. 공개해도 되는 파일인지 확인해야 승인할 수 있습니다"
        RightsStatus.NOT_PUBLISHABLE -> "공개할 수 없는 파일을 썼습니다. 공개해도 되는 파일로 바꾼 뒤 1차 확인부터 다시 하세요"
    }
}
