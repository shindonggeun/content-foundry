package foundry.domainlayer.content.domain.model

import foundry.domainlayer.content.domain.model.ClaimTarget.CAPTION
import foundry.domainlayer.content.domain.model.ClaimTarget.NARRATION
import foundry.domainlayer.content.domain.model.ClaimTarget.TITLE
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class RevisionClaimsTest {
    private val topic = UUID.fromString("0b1f6c52-7d0e-4c1a-9a55-2f1f0c7e1a01")
    private val first = ClaimRef(UUID.fromString("1a6f0f1e-3c8b-4b6e-8f57-6d1f7c2b9e01"), 2)
    // 부호 있는 정수로 견주는 UUID.compareTo 로는 first 보다 앞이다
    private val second = ClaimRef(UUID.fromString("9c2d4b7a-5e1f-4a3c-b1d2-0e8f6a7c5b02"), 1)
    private val sample = listOf(
        ClaimEntry(ClaimPlace(TITLE), NoClaimReason.QUESTION),
        ClaimEntry(ClaimPlace(NARRATION, 1), first),
        ClaimEntry(ClaimPlace(NARRATION, 1), second),
        ClaimEntry(ClaimPlace(CAPTION, 2), NoClaimReason.DIRECTION),
    )

    private fun links(entries: List<ClaimEntry>) = ClaimLinks(topic, 3, entries)

    /** 기준값은 이 코드가 아니라 규칙만 보고 따로 계산했다. 규칙을 바꾸려면 claim-links-v2 로 올린다. */
    @Test
    fun `stored link hashes stay valid`() {
        assertEquals("08c5e9b0a74b07d6a424388b7c9932711b3c7a26371dc589f65a49675c1c8aa0", claimLinksHash(links(emptyList())))
        assertEquals("eb08c29a63eeeee1f13dd7d7990d323106626a9a30e9d00761f0e294e35469d0", claimLinksHash(links(sample)))
    }

    @Test
    fun `links keep one order whatever order they arrive in`() {
        val shuffled = links(sample.reversed())
        assertEquals(sample, shuffled.entries)
        assertEquals(claimLinksHash(links(sample)), claimLinksHash(shuffled))
    }

    @Test
    fun `any change to the links changes the hash`() {
        fun replaced(index: Int, change: ClaimEntry.() -> ClaimEntry) =
            links(sample.mapIndexed { i, entry -> if (i == index) entry.change() else entry })
        val others = listOf(
            ClaimLinks(UUID.randomUUID(), 3, sample),
            ClaimLinks(topic, 4, sample),
            links(sample.drop(1)),
            replaced(0) { copy(mark = NoClaimReason.OPINION) },
            replaced(0) { copy(place = ClaimPlace(NARRATION, 2)) },
            replaced(1) { copy(mark = first.copy(version = 3)) },
            replaced(1) { copy(mark = first.copy(claimId = UUID.randomUUID())) },
            replaced(1) { copy(place = ClaimPlace(CAPTION, 1)) },
            replaced(3) { copy(place = ClaimPlace(CAPTION, 1)) },
        )
        assertEquals(others.size + 1, (others + links(sample)).map(::claimLinksHash).toSet().size)
    }

    @Test
    fun `links that cannot be stored name their position`() {
        assertEquals(emptyMap<String, String>(), sample.problems(sceneCount = 2))
        fun refused(vararg entries: ClaimEntry) = entries.toList().problems(sceneCount = 2).keys
        // 없는 장면, 장면을 적은 제목, 장면이 없는 자막
        val nowhere = listOf(ClaimPlace(NARRATION, 0), ClaimPlace(CAPTION, 3), ClaimPlace(TITLE, 1), ClaimPlace(CAPTION))
        nowhere.forEach { assertEquals(setOf("entries/1"), refused(sample[0], ClaimEntry(it, first)), "$it") }

        val place = ClaimPlace(CAPTION, 1)
        fun marks(vararg marks: ClaimMark) = refused(*marks.map { ClaimEntry(place, it) }.toTypedArray())
        assertEquals(setOf("entries/2"), marks(first, second, first))
        assertEquals(setOf("entries/1"), marks(first, first.copy(version = 9)), "버전이 달라도 같은 주장이다")
        assertEquals(setOf("entries/1"), marks(first, NoClaimReason.OPINION))
        assertEquals(setOf("entries/1", "entries/2"), marks(NoClaimReason.OPINION, first, second))
        assertEquals(setOf("entries/1"), marks(NoClaimReason.OPINION, NoClaimReason.OPINION))
        val many = List(11) { ClaimRef(UUID.randomUUID(), 1) }
        assertEquals(emptySet<String>(), marks(*many.take(10).toTypedArray()))
        assertEquals(setOf("entries/10"), marks(*many.toTypedArray()))
    }

    /** 문구마다 글자가 다른 장면 셋. 제목과 모든 문구에 표시가 있다. */
    private val script = script("가", "나", "다")
    private val full = links(
        listOf(ClaimEntry(ClaimPlace(TITLE), NoClaimReason.QUESTION), ClaimEntry(ClaimPlace(NARRATION, 1), second)) +
            (1..3).map { ClaimEntry(ClaimPlace(NARRATION, it), first.copy(version = it)) } +
            (1..3).map { ClaimEntry(ClaimPlace(CAPTION, it), NoClaimReason.entries[it]) },
    )

    private fun script(vararg names: String) =
        RevisionDraft("제목", names.map { SceneDraft(durationMs = 1000, narration = "$it 내레이션", caption = "$it 자막") })

    /** 장면마다 이어진 내레이션의 주장 버전. 앞 revision 에서의 자리와 같다. 이어지지 않았으면 null. */
    private fun carried(after: RevisionDraft, before: RevisionDraft = script): List<Int?> {
        val covered = carryClaims(full, before, after).entries.groupBy({ it.place }, { it.mark })
        return after.scenes.indices.map { index ->
            val from = covered[ClaimPlace(NARRATION, index + 1)].orEmpty().filterIsInstance<ClaimRef>().find { it.claimId == first.claimId }
            // 자막의 표시도 같은 문구를 따라온다
            val reason = covered[ClaimPlace(CAPTION, index + 1)]?.single()
            assertEquals(from?.let { NoClaimReason.entries[it.version] }, reason)
            from?.version
        }
    }

    @Test
    fun `an edit outside the phrases keeps every link`() {
        val prompts = script.withScene(0) { copy(durationMs = 2000, imagePrompt = "cable", videoPrompt = "ship") }
        val kept = carryClaims(full, script, prompts)
        assertEquals(claimLinksHash(full), claimLinksHash(kept))
        assertEquals(topic to 3, kept.topicId to kept.researchRevision)
    }

    @Test
    fun `a changed phrase loses its links and the others keep theirs`() {
        val edited = script.copy(title = "제목!").withScene(1) { copy(narration = "$narration.") }
        val lost = setOf(ClaimPlace(TITLE), ClaimPlace(NARRATION, 2))
        assertEquals(full.entries.filterNot { it.place in lost }, carryClaims(full, script, edited).entries)
        // 다른 종류의 문구로 옮긴 글자에는 잇지 않는다
        val swapped = script.withScene(0) { copy(narration = caption, caption = narration) }
        assertEquals(full.entries.filterNot { it.place.sceneSeq == 1 }, carryClaims(full, script, swapped).entries)
    }

    @Test
    fun `links follow scenes that are inserted, moved or removed`() {
        assertEquals(listOf(null, 1, 2, 3), carried(script("라", "가", "나", "다")))
        assertEquals(listOf(3, 1, 2), carried(script("다", "가", "나")))
        assertEquals(listOf(1, 3), carried(script("가", "다")))
        assertEquals(listOf(null), carried(script("라")))
        // 앞에서 하나뿐이던 문구를 되풀이하면 둘 다 그 문구의 표시를 받는다
        assertEquals(listOf(1, 1, 2, 3), carried(script("가", "가", "나", "다")))
    }

    @Test
    fun `repeated phrases with different marks are linked only where nothing moved`() {
        val repeated = script("가", "가", "다")
        assertEquals(listOf(1, 2, 3), carried(repeated, before = repeated))
        assertEquals(listOf(1, 2, null), carried(script("가", "가", "라"), before = repeated))
        // 같은 자리에 같은 글자가 있어도 앞의 둘 가운데 어느 것인지 알 수 없다
        assertEquals(listOf(null, null, null, 3), carried(script("라", "가", "가", "다"), before = repeated))
        assertEquals(listOf(null, 3), carried(script("가", "다"), before = repeated))
        assertEquals(listOf(null, null, null, 3), carried(script("가", "가", "가", "다"), before = repeated))
    }

    @Test
    fun `swapped scenes with the same narration do not trade their links`() {
        val before = script.withScene(1) { copy(narration = script.scenes[0].narration) }
        val swapped = before.copy(scenes = listOf(before.scenes[1], before.scenes[0], before.scenes[2]))
        val kept = carryClaims(full, before, swapped).entries.groupBy({ it.place }, { it.mark })
        listOf(1, 2).forEach { assertEquals(null, kept[ClaimPlace(NARRATION, it)]) }
        assertEquals(listOf(NoClaimReason.entries[2]), kept[ClaimPlace(CAPTION, 1)])
        assertEquals(listOf(NoClaimReason.entries[1]), kept[ClaimPlace(CAPTION, 2)])
    }

    @Test
    fun `repeated phrases with equal marks keep them wherever they go`() {
        val before = script("가", "가", "다")
        val equal = links(listOf(1, 2).map { ClaimEntry(ClaimPlace(NARRATION, it), first) })
        val carried = carryClaims(equal, before, script("라", "가", "다", "가")).entries
        assertEquals(listOf(2, 4).map { ClaimEntry(ClaimPlace(NARRATION, it), first) }, carried)
    }

    /** 문구를 몇 번 되풀이해도 한 문구의 표시는 늘지 않는다. 그래서 이은 묶음은 DB 의 상한을 넘지 않는다. */
    @Test
    fun `carried links can always be stored`() {
        val marks = List(10) { ClaimEntry(ClaimPlace(NARRATION, 1), ClaimRef(UUID.randomUUID(), 1)) } +
            List(10) { ClaimEntry(ClaimPlace(CAPTION, 1), ClaimRef(UUID.randomUUID(), 1)) }
        val longest = script(*Array(60) { "가" })
        val spread = carryClaims(links(marks), script("가"), longest)
        assertEquals(1200, spread.entries.size)
        assertEquals(emptyMap<String, String>(), spread.entries.problems(sceneCount = 60))
    }
}
