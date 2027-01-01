package foundry.domainlayer.render.domain.model

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.AssetRightsBlockReason
import foundry.domainlayer.asset.domain.model.AssetRightsReport
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.content.domain.model.ContentState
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
 * 완성본에 든 파일을 함께 읽은 것. [files] 는 [FinishedRender.inputIds] 의 지금 값이고 찾지 못한 것은 빠져 있다.
 * [videoRights] 는 [files] 의 영상을 모두 물은 권리 기록이다. [complete] 가 false 면 어떤 파일이 들었는지 모르거나 찾지 못한 것이 있다.
 */
class RenderFiles(val files: List<RenderInput>, val videoRights: AssetRightsReport, val complete: Boolean) {
    /** 최종 영상 승인이 묶을 권리 기록. 막힌 영상이나 모르는 파일이 있으면 승인할 수 없고 빠진 기록이 있을 수 있어 null 이다. */
    val rightsRecordIds: List<UUID>? get() = videoRights.takeIf { complete && it.blockers.isEmpty() }?.rightsRecordIds
}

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
 * 완성한 뒤 장면의 영상을 바꿀 수 있으므로 [videos], 곧 지금 합성하면 장면에 쓸 영상([sceneVideos])으로 권리를 판정하지 않는다.
 * 장면 번호를 알리고 바뀌었는지 볼 때만 쓴다.
 * [voices] 는 사람이 확인한 앱 음성의 파일이다. 장면 영상의 목소리를 쓰면 비어 있고, 어떤 음성인지 몰라 부르는 쪽이 이미 막았으면
 * null 이다. [reported] 는 부르는 쪽이 음성의 상업 이용이나 소리의 권리 기록에서 이미 이유를 찾은 파일이다. 같은 이유를 되풀이하지
 * 않게 뺀다. 할 일은 [state] 마다 다르다.
 */
fun renderBlocks(
    render: FinishedRender, videos: List<SceneVideo>, contents: RenderFiles, voices: Set<UUID>? = emptySet(),
    reported: Set<UUID> = emptySet(), state: ContentState = ContentState.REVIEW_REQUIRED,
): List<RenderBlock> {
    val files = contents.files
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
    val unusable = contents.videoRights.blockers.associate { it.assetId to it.reason }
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
        val reason = fileProblem(file, unusable[id], made = shown.any { it.made }, state) ?: continue
        shown.map { it.sceneNo }.ifEmpty { listOf(null) }.mapTo(problems) { RenderBlock(it, reason) }
    }
    // 장면에 없는 파일 여럿이 같은 이유면 한 번만 알린다
    return problems.distinct().sortedBy { it.sceneNo }
}

/** 앱이 만든 영상([made])은 반려한 뒤 새 제작이 다시 만들지만 지금은 또 모의 영상이다. 공개할 수 있게 하는 길은 그 장면에 다른 영상을 연결하는 것이다. */
private fun fileProblem(file: RenderInput?, unusable: AssetRightsBlockReason?, made: Boolean, state: ContentState): String? = when {
    file == null && made -> "앱이 만든 장면 영상을 찾을 수 없습니다. 이 장면에 영상을 가져와 연결한 뒤 1차 확인을 다시 하세요"
    file == null -> "완성본에 쓴 파일을 찾을 수 없습니다. 장면 영상을 확인하세요. $REMAKE"
    file.sourceMode == SourceMode.MOCK && made ->
        "앱이 시험용으로 만든 장면 영상을 썼습니다. 이 장면에 실제 영상을 가져와 연결한 뒤 1차 확인을 다시 하세요"
    file.sourceMode == SourceMode.MOCK -> "시험용으로 만든 파일을 썼습니다. 실제 영상으로 바꾼 뒤 1차 확인부터 다시 하세요"
    file.kind == AssetKind.VIDEO -> unusable?.let { videoRightsProblem(it, imported = file.sourceMode == SourceMode.MANUAL_IMPORT, state) }
    else -> soundRightsProblem(file)
}

/**
 * 완성본에 든 영상의 권리 기록 때문에 승인할 수 없는 이유. 파일의 권리 상태는 보지 않는다. 만료를 모르고, 장면에 쓴 다른 완성본은 확인한
 * 사람 없이 입력의 값을 물려받는다. 가져온 영상([imported])에만 기록할 수 있으므로 나머지는 바꾸라고 알린다.
 *
 * 승인한 뒤에는 권리를 다시 확인해도 앞의 승인이 살아나지 않는다. 권리부터 기록하면 이유가 사라져 다음 할 일을 알 수 없으므로 앞 상태로
 * 돌아가는 일을 먼저 적는다. 업로드를 시작한 뒤의 할 일은 그 단계를 만들 때 정한다.
 */
private fun videoRightsProblem(reason: AssetRightsBlockReason, imported: Boolean, state: ContentState): String {
    val confirm = when (state) {
        ContentState.REVIEW_REQUIRED -> "공개해도 되는 영상인지 확인해 기록해야 승인할 수 있습니다"
        ContentState.APPROVED -> "장면 영상을 풀었다가 다시 연결하고, 공개해도 되는 영상인지 확인해 기록한 뒤 1차 확인을 다시 하세요"
        else -> "공개해도 되는 영상인지 확인해 기록한 뒤 1차 확인을 다시 하세요"
    }
    return when {
        !imported -> "앱이 만든 영상을 써서 이용 권리를 확인할 수 없습니다. 이 장면에 영상을 가져와 연결한 뒤 1차 확인을 다시 하세요"
        reason == AssetRightsBlockReason.UNCONFIRMED -> "완성본에 쓴 영상의 이용 권리를 아직 확인하지 않았습니다. $confirm"
        reason == AssetRightsBlockReason.EXPIRED -> "완성본에 쓴 영상의 이용 기한이 지났습니다. $confirm"
        else -> "공개할 수 없다고 기록한 영상을 썼습니다. 공개해도 되는 영상으로 바꾼 뒤 1차 확인부터 다시 하세요"
    }
}

/**
 * 앱 음성과 소리 계획의 음원. 상업 이용과 만료는 부르는 쪽이 따로 본다. 여기에는 영상 같은 확인 기록이 없어 파일의 권리 상태로 막는다.
 */
private fun soundRightsProblem(file: RenderInput): String? = when (file.rightsStatus) {
    RightsStatus.CLEARED -> null
    RightsStatus.REVIEW_REQUIRED -> "완성본에 쓴 파일의 이용 권리를 아직 확인하지 않았습니다. 공개해도 되는 파일인지 확인해야 승인할 수 있습니다"
    RightsStatus.NOT_PUBLISHABLE -> "공개할 수 없는 파일을 썼습니다. 공개해도 되는 파일로 바꾼 뒤 1차 확인부터 다시 하세요"
}
