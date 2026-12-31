package foundry.domainlayer.content.domain.model

import foundry.support.Contracts
import foundry.support.sampleDraft
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** P2-19: 두 revision 을 자리로 견주는 규칙. 조회와 권한은 `RevisionDiffPostgresTest` 가 본다. */
class RevisionDiffTest {
    /** 필드마다 그 필드만 바꾼다. 장면에 필드를 더하면 여기에도 더해야 한다. */
    private val changes: Map<String, SceneDraft.() -> SceneDraft> = mapOf(
        "durationMs" to { copy(durationMs = durationMs + 1) },
        "narration" to { copy(narration = "$narration.") },
        "caption" to { copy(caption = "$caption.") },
        // 둘째 장면에는 영상 프롬프트만 있다. 없던 값이 생기거나 있던 값이 사라진 것도 차이다
        "imagePrompt" to { copy(imagePrompt = "그림") },
        "videoPrompt" to { copy(videoPrompt = null) },
    )

    @Test
    fun `every field of a scene is compared`() {
        assertEquals(SceneDraft::class.java.declaredFields.map { it.name }.toSet(), changes.keys)
        val names = Contracts.openApi.at("/components/schemas/SceneDiff/properties/changedFields/items/enum")
        assertEquals(names.values().map { it.asString() }, changes.keys.toList())
        changes.forEach { (field, change) ->
            assertScenes(sampleDraft, sampleDraft.withScene(1, change), "1 UNCHANGED []", "2 CHANGED [$field]")
        }
        val all = changes.values.fold(sampleDraft) { draft, change -> draft.withScene(1, change) }
        assertScenes(sampleDraft, all, "1 UNCHANGED []", "2 CHANGED ${changes.keys}")
    }

    @Test
    fun `scenes are compared by their place`() {
        val (first, second) = sampleDraft.scenes
        val longer = sampleDraft.copy(scenes = listOf(first, second, first))
        val added = assertScenes(sampleDraft, longer, "1 UNCHANGED []", "2 UNCHANGED []", "3 ADDED []")
        assertEquals(listOf(null, longer.scenes[2]), added[2].let { listOf(it.from?.content, it.to?.content) })
        val removed = assertScenes(longer, sampleDraft, "1 UNCHANGED []", "2 UNCHANGED []", "3 REMOVED []")
        assertEquals(listOf(longer.scenes[2], null), removed[2].let { listOf(it.from?.content, it.to?.content) })
        // 앞에 끼워 넣으면 같은 장면도 다른 자리다
        val moved = "CHANGED ${changes.keys}"
        assertScenes(sampleDraft, longer.copy(scenes = listOf(second, first, second)), "1 $moved", "2 $moved", "3 ADDED []")
    }

    @Test
    fun `title is compared on its own`() {
        val renamed = sampleDraft.copy(title = "다른 제목")
        assertScenes(sampleDraft, renamed, "1 UNCHANGED []", "2 UNCHANGED []")
        assertEquals(true, revision(sampleDraft).diffTo(revision(renamed)).titleChanged)
        assertScenes(sampleDraft, sampleDraft, "1 UNCHANGED []", "2 UNCHANGED []")
    }

    /** 내용의 해시가 다르면 제목이나 어느 장면이든 바뀐 것으로 나오고, 같으면 아무것도 나오지 않는다. */
    private fun assertScenes(from: RevisionDraft, to: RevisionDraft, vararg expected: String): List<SceneDiff> {
        val diff = revision(from).diffTo(revision(to))
        assertEquals(expected.toList(), diff.scenes.map { "${it.seq} ${it.change} ${it.changedFields}" })
        assertEquals(diff.identical, !diff.titleChanged && diff.scenes.all { it.change == SceneChange.UNCHANGED })
        return diff.scenes
    }

    private fun revision(draft: RevisionDraft): Revision {
        val summary =
            RevisionSummary(UUID.randomUUID(), 1, draft.title, draft.scenes.size, contentHash(draft), Instant.EPOCH, claims = null)
        val scenes = draft.scenes.mapIndexed { index, scene -> Scene(UUID.randomUUID(), index + 1, scene) }
        return Revision(UUID.randomUUID(), UUID.randomUUID(), summary, scenes, source = null, replacedSeq = null)
    }
}
