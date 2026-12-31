package foundry.domainlayer.render.domain.model

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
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
    /** 합성에 쓴 소리 계획. null 이면 쓰지 않았다. */
    val soundPlan: RecordedSoundPlan?,
    /** 합성에 쓴 파일. 비어 있지 않다. null 이면 기록을 읽을 수 없어 무엇이 들었는지 모른다. */
    val inputIds: Set<UUID>?,
    val createdAt: Instant,
)

/**
 * 렌더 기록에 적힌 소리 계획. [recorded] 는 기록의 글자를 그대로 둔 것이다. [id] 는 그 글자가 이 제작의 대본으로 만든 계획일 때만 있고,
 * null 이면 어떤 소리가 들었는지 모른다. [assetIds] 는 그 계획의 음악과 효과음 파일이다.
 */
class RecordedSoundPlan(val recorded: String, val id: UUID?, val assetIds: Set<UUID>)

/**
 * 완성본을 승인할 수 없는 이유 하나. 든 파일의 문제와, 부르는 쪽이 따로 찾은 음성, 소리의 권리, 제작의 문제를 함께 담는다.
 * [sceneNo] 는 1부터 센 장면 번호고 null 이면 완성본 전체의 문제다. [reason] 은 화면에 그대로 나온다.
 */
data class RenderBlock(val sceneNo: Int?, val reason: String)

/** 반려하기 전에는 1차 확인이 같은 완성본을 답한다. 반려한 뒤에도 새 제작이 생길 때까지 이 이유를 보이므로 둘 다 맞게 적는다. */
private const val REMAKE = "완성본을 새로 만들려면 1차 확인을 다시 하세요. 아직 반려하지 않았으면 먼저 반려하세요"

/** 합성에 어떤 음악과 효과음을 썼는지 알 수 없을 때의 이유. */
private const val UNKNOWN_SOUND = "완성본에 어떤 소리를 썼는지 확인할 수 없습니다. $REMAKE"

/**
 * [render] 에 든 파일 때문에 승인할 수 없는 이유 모두. 완성본 전체의 문제가 앞이고 나머지는 장면 순서다. 모르는 것은 막는다.
 *
 * [files] 는 [FinishedRender.inputIds] 의 지금 값이고 찾지 못한 것은 빠져 있다. 완성한 뒤 장면의 영상을 바꿀 수 있으므로 [videos], 곧 지금
 * 합성하면 장면에 쓸 영상([sceneVideos])으로 권리를 판정하지 않는다. 장면 번호를 알리고 바뀌었는지 볼 때만 쓴다.
 * [voices] 는 사람이 확인한 앱 음성의 파일이다. 장면 영상의 목소리를 쓰면 비어 있고, 어떤 음성인지 몰라 부르는 쪽이 이미 막았으면
 * null 이다. [reported] 는 부르는 쪽이 음성의 상업 이용이나 소리의 권리 기록에서 이미 이유를 찾은 파일이다. 같은 이유를 되풀이하지
 * 않게 뺀다.
 */
fun renderBlocks(
    render: FinishedRender, videos: List<SceneVideo>, files: List<RenderInput>, voices: Set<UUID>? = emptySet(),
    reported: Set<UUID> = emptySet(),
): List<RenderBlock> {
    val problems = mutableListOf<RenderBlock>()
    if (render.mock) problems += RenderBlock(null, "시험용 파일로 만든 완성본입니다. 실제 파일로 바꾼 뒤 1차 확인부터 다시 하세요")
    // 이 제작의 계획이 아니거나, 확인한 음성도 계획한 소리도 아닌 것이 들었으면 무엇의 권리를 볼지 모른다
    val planned = render.soundPlan?.assetIds.orEmpty()
    val stray = voices != null && files.any { it.kind == AssetKind.AUDIO && it.assetId !in voices && it.assetId !in planned }
    if (stray || render.soundPlan != null && render.soundPlan.id == null) problems += RenderBlock(null, UNKNOWN_SOUND)
    val inputs = render.inputIds ?: return problems +
        RenderBlock(null, "완성본에 어떤 파일을 썼는지 확인할 수 없습니다. $REMAKE")

    val current = videos.map { it.assetId }
    val found = files.associateBy { it.assetId }
    if (voices != null && !inputs.containsAll(voices)) {
        problems += RenderBlock(null, "완성본에 든 음성이 1차 확인에서 고른 음성과 다릅니다. $REMAKE")
    }
    // 음성과 음원은 장면에 연결하지 않는다. 찾지 못한 파일은 종류를 모른다
    val used = files.filter { it.kind == AssetKind.VIDEO }.map { it.assetId }
    val changed = current.any { it !in inputs } || !current.containsAll(used)
    if (changed) {
        problems += RenderBlock(null, "완성한 뒤 장면 영상이 바뀌었습니다. 지금 영상으로 완성본을 다시 만들도록 1차 확인부터 다시 하세요")
    }
    for (id in inputs - reported) {
        val file = found[id]
        // 장면에서 뺀 영상은 다시 만들면 들지 않으므로 권리를 확인하거나 바꾸라고 하지 않는다. 지운 영상도 같다
        if (changed && id !in current && (file == null || file.kind == AssetKind.VIDEO)) continue
        val shown = videos.filter { it.assetId == id }
        val reason = fileProblem(file, made = shown.any { it.made }) ?: continue
        shown.map { it.sceneNo }.ifEmpty { listOf(null) }.mapTo(problems) { RenderBlock(it, reason) }
    }
    // 장면에 없는 파일 여럿이 같은 이유면 한 번만 알린다
    return problems.distinct().sortedBy { it.sceneNo }
}

/** 앱이 만든 영상([made])은 반려한 뒤 새 제작이 다시 만들지만 지금은 또 모의 영상이다. 공개할 수 있게 하는 길은 그 장면에 다른 영상을 연결하는 것이다. */
private fun fileProblem(file: RenderInput?, made: Boolean): String? = when {
    file == null && made -> "앱이 만든 장면 영상을 찾을 수 없습니다. 이 장면에 영상을 가져와 연결한 뒤 1차 확인을 다시 하세요"
    file == null -> "완성본에 쓴 파일을 찾을 수 없습니다. 장면 영상을 확인하세요. $REMAKE"
    file.sourceMode == SourceMode.MOCK && made ->
        "앱이 시험용으로 만든 장면 영상을 썼습니다. 이 장면에 실제 영상을 가져와 연결한 뒤 1차 확인을 다시 하세요"
    file.sourceMode == SourceMode.MOCK -> "시험용으로 만든 파일을 썼습니다. 실제 영상으로 바꾼 뒤 1차 확인부터 다시 하세요"
    else -> rightsProblem(file)
}

/**
 * 완성본에 든 파일의 권리 때문에 승인할 수 없는 이유. 최종 영상 승인에서 파일의 권리 상태를 보는 곳은 여기뿐이다. 조회, 접수, 유효한
 * 승인의 판정이 모두 `FinishedRenders.findBlocks` 로 온다. 장면 영상의 권리를 확인한 기록이 생기면 여기서 그 기록을 본다.
 * 앱 음성과 소리 계획의 음원도 이 함수를 지난다. 상업 이용과 만료는 부르는 쪽이 따로 보지만, 여기를 영상의 기록만 보게 바꾸면 음성이나
 * 음악이 든 완성본이 모두 막힌다.
 */
private fun rightsProblem(file: RenderInput): String? = when (file.rightsStatus) {
    RightsStatus.CLEARED -> null
    RightsStatus.REVIEW_REQUIRED -> "완성본에 쓴 파일의 이용 권리를 아직 확인하지 않았습니다. 공개해도 되는 파일인지 확인해야 승인할 수 있습니다"
    RightsStatus.NOT_PUBLISHABLE -> "공개할 수 없는 파일을 썼습니다. 공개해도 되는 파일로 바꾼 뒤 1차 확인부터 다시 하세요"
}
