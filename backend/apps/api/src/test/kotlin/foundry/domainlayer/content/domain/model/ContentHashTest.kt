package foundry.domainlayer.content.domain.model

import foundry.support.sampleDraft
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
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

    /** 저장된 승인이 이 값으로 유효한지 정해진다. 바꾸려면 접두어를 올린다. 그 접두어의 승인이 모두 무효가 된다. */
    @Test
    fun `stored approvals stay valid`() {
        val id = UUID.fromString("3f2b9c1e-8a4d-4c5f-9b7a-1d2e3f405162")
        val approved = UUID.fromString("7c9a1f04-52d3-4e8b-a6c0-91b27f3e5d18")
        fun subject(claims: ClaimSetDigest?, revision: UUID = id, evidence: UUID? = approved) =
            scriptSubjectHash(RevisionSummary(revision, 1, sampleDraft.title, 2, base, Instant.EPOCH, claims), evidence)
        assertEquals("f977f428a4e0dccf5390bfb1e1ff1d9fc3d60aed33f3aa5578fc5df64f69b0c9", subject(claims = null))
        // 연결 묶음이 없으면 근거 승인과 관계없다
        assertEquals(subject(claims = null), subject(claims = null, evidence = null))
        val links = ClaimSetDigest(2, "eb08c29a63eeeee1f13dd7d7990d323106626a9a30e9d00761f0e294e35469d0", id, researchRevision = 1)
        assertEquals("09e35d01e95f68d7a3b1dbf4b46344704fd5e9912af1f2d6828e8457aee599be", subject(links))
        assertEquals("e7a7652c7cdc27afb1865eca71f6fddbc1b38c26f258d8f9c013703649d9ad02", subject(links, evidence = null))
        // 다른 revision, 앞의 연결로 되돌린 묶음, 다른 연결, 다시 승인한 근거
        val others = listOf(
            subject(claims = null, UUID.randomUUID()), subject(links, UUID.randomUUID()),
            subject(links.copy(setNo = 3)), subject(links.copy(linksHash = base)), subject(links, evidence = UUID.randomUUID()),
        )
        assertEquals(8, (others + subject(claims = null) + subject(links) + subject(links, evidence = null)).toSet().size)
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
