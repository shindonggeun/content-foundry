package foundry

import foundry.application.content.contentHash
import foundry.application.content.scriptSubjectHash
import foundry.support.sampleDraft
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class ContentHashTest {
    private val base = contentHash(sampleDraft)

    /** 기준값은 이 코드가 아니라 규칙만 보고 따로 계산했다. 규칙을 바꾸려면 content-v2 로 올린다. */
    @Test
    fun `stored hashes stay valid`() {
        assertEquals("e2bd91f26e2981813badb51bf36efdb301bedd7181a06839937f44e9c9bb488a", base)
        assertEquals(
            "31b67d63a10e9bee56d15b940599d8ddad7c7966200b16418d54977ed678ebda",
            contentHash(sampleDraft.copy(scenes = sampleDraft.scenes.reversed())),
        )
        assertEquals(
            "a9bc538d7d68a2cdfd5a1e6e1e519430970418ebffc17a66420d20b474d69c1c",
            contentHash(sampleDraft.withScene(1) { copy(durationMs = 7001) }),
        )
        assertEquals(
            "a33ab7f36935e8e4e9a70b2319530227314b0df358929d6fe3500e69b0f44429",
            contentHash(sampleDraft.withScene(0) { copy(imagePrompt = null, videoPrompt = imagePrompt) }),
        )
    }

    /** 저장된 승인이 이 값으로 유효한지 정해진다. 바꾸려면 approval-script-v2 로 올린다. 모든 승인이 무효가 된다. */
    @Test
    fun `stored approvals stay valid`() {
        val revision = UUID.fromString("3f2b9c1e-8a4d-4c5f-9b7a-1d2e3f405162")
        assertEquals("f977f428a4e0dccf5390bfb1e1ff1d9fc3d60aed33f3aa5578fc5df64f69b0c9", scriptSubjectHash(revision, base))
        assertNotEquals(scriptSubjectHash(revision, base), scriptSubjectHash(UUID.randomUUID(), base))
    }

    @Test
    fun `same content has the same hash`() =
        assertEquals(base, contentHash(sampleDraft.copy(scenes = sampleDraft.scenes.map { it.copy() })))

    @Test
    fun `any change to the title or one scene changes the hash`() {
        val others = listOf(
            sampleDraft.copy(title = "${sampleDraft.title}."),
            sampleDraft.withScene(1) { copy(durationMs = 7001) },
            sampleDraft.withScene(1) { copy(narration = "$narration.") },
            sampleDraft.withScene(1) { copy(caption = "$caption.") },
            sampleDraft.withScene(1) { copy(imagePrompt = "a") },
            sampleDraft.withScene(1) { copy(videoPrompt = null) },
            // 옆 칸으로 옮긴 값과 경계를 옮긴 값도 다르다
            sampleDraft.withScene(1) { copy(imagePrompt = videoPrompt, videoPrompt = null) },
            sampleDraft.withScene(1) { copy(narration = narration.dropLast(1), caption = narration.last() + caption) },
            sampleDraft.copy(scenes = sampleDraft.scenes.reversed()),
            sampleDraft.copy(scenes = sampleDraft.scenes.take(1)),
            sampleDraft.copy(scenes = sampleDraft.scenes + sampleDraft.scenes.last()),
        )
        assertEquals(others.size + 1, (others.map(::contentHash) + base).toSet().size)
    }
}
