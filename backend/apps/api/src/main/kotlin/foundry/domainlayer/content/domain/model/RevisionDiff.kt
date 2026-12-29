package foundry.domainlayer.content.domain.model

/** 견주는 필드. 이름이 그대로 응답에 나간다. 장면에 필드를 더하고 여기서 빠뜨리면 `RevisionDiffTest` 가 실패한다. */
private val SCENE_FIELDS = listOf(
    SceneDraft::durationMs,
    SceneDraft::narration,
    SceneDraft::caption,
    SceneDraft::imagePrompt,
    SceneDraft::videoPrompt,
)

class RevisionDiff(val from: RevisionSummary, val to: RevisionSummary, val scenes: List<SceneDiff>) {
    val identical: Boolean get() = from.contentHash == to.contentHash
    val titleChanged: Boolean get() = from.title != to.title
}

/** 그 자리에 장면이 없는 쪽은 null 이다. [changedFields] 는 양쪽에 다 있을 때만 채운다. */
class SceneDiff(val seq: Int, val from: Scene?, val to: Scene?) {
    val changedFields: List<String> =
        if (from == null || to == null) emptyList()
        else SCENE_FIELDS.filter { it.get(from.content) != it.get(to.content) }.map { it.name }

    val change: SceneChange
        get() = when {
            from == null -> SceneChange.ADDED
            to == null -> SceneChange.REMOVED
            changedFields.isEmpty() -> SceneChange.UNCHANGED
            else -> SceneChange.CHANGED
        }
}

/** `contracts/openapi.yaml` 의 `SceneChange` 와 같다. */
enum class SceneChange { UNCHANGED, CHANGED, ADDED, REMOVED }

/** 같은 콘텐츠의 두 revision 을 자리(`seq`)로 견준다. 장면을 끼워 넣으면 그 뒤의 장면도 바뀐 것으로 나온다. */
fun Revision.diffTo(to: Revision): RevisionDiff {
    val before = scenes.associateBy { it.seq }
    val after = to.scenes.associateBy { it.seq }
    val seqs = (before.keys + after.keys).sorted()
    return RevisionDiff(summary, to.summary, seqs.map { SceneDiff(it, before[it], after[it]) })
}
