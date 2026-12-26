package foundry

import foundry.application.content.RevisionDraft
import foundry.application.content.problems
import foundry.support.sampleDraft
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class RevisionRulesTest {
    @Test
    fun `values at the limits are allowed`() {
        assertProblems(sampleDraft)
        assertProblems(sampleDraft.copy(title = "가"))
        // 이모지는 UTF-16 으로 두 글자지만 한 자로 센다. VARCHAR 와 같은 단위다
        assertProblems(sampleDraft.copy(title = "😀".repeat(100)))
        assertProblems(sampleDraft.copy(scenes = List(60) { sampleDraft.scenes[0] }))
        assertProblems(sampleDraft.withScene(0) { copy(durationMs = 1) }.withScene(1) { copy(durationMs = 60_000) })
        assertProblems(sampleDraft.withScene(0) { copy(imagePrompt = null, videoPrompt = null) })
        assertProblems(
            sampleDraft.withScene(0) {
                copy(
                    narration = "가".repeat(1000), caption = "가".repeat(500),
                    imagePrompt = "a".repeat(2000), videoPrompt = "a\n".repeat(1000),
                )
            },
        )
    }

    @Test
    fun `values past the limits name their place`() {
        assertProblems(sampleDraft.copy(title = "가".repeat(101)), "title")
        listOf(0, 61).forEach { count ->
            assertProblems(sampleDraft.copy(scenes = List(count) { sampleDraft.scenes[0] }), "scenes")
        }
        listOf(0, 60_001).forEach { duration ->
            assertProblems(sampleDraft.withScene(1) { copy(durationMs = duration) }, "scenes/1/durationMs")
        }
        assertProblems(
            sampleDraft.withScene(0) {
                copy(
                    narration = "가".repeat(1001), caption = "가".repeat(501),
                    imagePrompt = "a".repeat(2001), videoPrompt = "a".repeat(2001),
                )
            },
            "scenes/0/narration", "scenes/0/caption", "scenes/0/imagePrompt", "scenes/0/videoPrompt",
        )
    }

    /** 빈 값, 공백, 전각 공백, 탭, NUL, 짝 없는 surrogate 둘, NFD 로 적은 한글 */
    @ParameterizedTest
    @ValueSource(strings = ["", "  ", "\u3000", "a\tb", "a\u0000", "a\uD800", "\uDC00a", "\u1100\u1161"])
    fun `text that cannot be stored or compared is refused`(text: String) {
        assertProblems(sampleDraft.copy(title = text), "title")
        assertProblems(
            sampleDraft.withScene(1) { copy(narration = text, caption = text, imagePrompt = text, videoPrompt = text) },
            "scenes/1/narration", "scenes/1/caption", "scenes/1/imagePrompt", "scenes/1/videoPrompt",
        )
    }

    @Test
    fun `only the title is a single line`() {
        assertProblems(sampleDraft.copy(title = "a\nb"), "title")
        assertProblems(sampleDraft.withScene(0) { copy(narration = "a\n\nb") })
        assertProblems(sampleDraft.withScene(0) { copy(narration = "a\r\nb") }, "scenes/0/narration")
        assertProblems(sampleDraft.withScene(0) { copy(narration = "\n") }, "scenes/0/narration")
    }

    private fun assertProblems(draft: RevisionDraft, vararg names: String) =
        assertEquals(names.toSet(), draft.problems().keys)
}
