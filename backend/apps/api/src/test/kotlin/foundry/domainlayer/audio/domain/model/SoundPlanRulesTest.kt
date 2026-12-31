package foundry.domainlayer.audio.domain.model

import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.support.sampleSoundRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Instant
import java.util.UUID

class SoundPlanRulesTest {
    /** `UUID.compareTo` 로는 [high] 가 앞이다. */
    private val low = UUID.fromString("7fffffff-0000-4000-8000-000000000000")
    private val high = UUID.fromString("80000000-0000-4000-8000-000000000000")

    @ParameterizedTest
    @CsvSource(
        "-16, -17, -14",
        "-16, -30, -1",
        "-16, -31, 0",
        // 작은 음악을 키우지 않는다
        "-16, -32, 0",
        "-30, -5, -40",
        "-31, -5, -40",
    )
    fun `music is set 15 LU under the narration within the gain range`(narration: Int, music: Int, gainDb: Int) =
        assertEquals(gainDb, musicGainDb(narration, music))

    @Test
    fun `music rotates from the longest unused in any order of candidates`() {
        val (first, second, third) = List(3) { track() }
        val lastUsed = mapOf(first.id to at(2), second.id to at(1), third.id to at(3))
        fun select(vararg tracks: AudioTrack, used: Map<UUID, Instant> = lastUsed) =
            tracks.toList().let { listOf(it, it.reversed()) }.map { selectMusic(it, null, used)?.id }.toSet().single()

        assertEquals(second.id, select(first, second, third))
        // 쓴 적이 없는 것이 가장 앞이다
        val unused = track()
        assertEquals(unused.id, select(first, second, third, unused))
        assertEquals(low, select(track(low), track(high), used = emptyMap()))
        assertEquals(low, select(track(low), track(high), used = mapOf(low to at(1), high to at(1))))
        assertEquals(null, selectMusic(emptyList(), null, lastUsed))
    }

    @Test
    fun `content keeps its music while it can be used`() {
        val (mine, other) = List(2) { track() }
        val lastUsed = mapOf(mine.id to at(9))
        assertEquals(mine, selectMusic(listOf(other, mine), mine.id, lastUsed))
        assertEquals(other, selectMusic(listOf(other), mine.id, lastUsed))
    }

    @Test
    fun `effect registered first is used for its purpose`() {
        val early = track(createdAt = at(1), purpose = EffectPurpose.EMPHASIS)
        val transition = track(createdAt = at(0), purpose = EffectPurpose.TRANSITION)
        val late = track(createdAt = at(2), purpose = EffectPurpose.EMPHASIS)
        assertEquals(early, selectEffect(listOf(late, transition, early), EffectPurpose.EMPHASIS))
        assertEquals(null, selectEffect(listOf(late, early), EffectPurpose.TRANSITION))
        val same = listOf(high, low).map { track(it, purpose = EffectPurpose.TRANSITION) }
        assertEquals(low, selectEffect(same, EffectPurpose.TRANSITION)?.id)
        // 쓰던 것이 있으면 유지한다. 다른 자리에 쓰던 것은 상관없다
        assertEquals(late, selectEffect(listOf(late, early), EffectPurpose.EMPHASIS, setOf(late.id, transition.id)))
        assertEquals(early, selectEffect(listOf(late, early), EffectPurpose.EMPHASIS, setOf(transition.id)))
    }

    @Test
    fun `effects start in order without overlapping`() {
        val (transition, emphasis) = track(durationMs = 1000) to track(durationMs = 400)
        val request = request(durationMs = 10_000, transitions = listOf(6000, 2000, 2999), emphases = listOf(3000, 2900, 6000))
        val placed = placeEffects(request, transition, emphasis)
        // 2900 과 2999 는 2000 의 전환이 끝나기 전이고, 6000 은 강조가 먼저다. 끝나는 순간인 3000 에는 놓는다
        assertEquals(
            listOf(2000 to transition.id, 3000 to emphasis.id, 6000 to emphasis.id),
            placed.map { it.startMs to it.trackId },
        )
        assertEquals(setOf(-12), placed.map { it.gainDb }.toSet())
        assertEquals(listOf(1000, 400, 400), placed.map { it.durationMs })
        assertEquals(transition.assetId, placed[0].assetId)

        // 소리가 없는 자리는 다른 자리를 막지 않는다
        assertEquals(listOf(2000, 6000), placeEffects(request, transition, null).map { it.startMs })
        assertEquals(emptyList<Int>(), placeEffects(request, null, null).map { it.startMs })
    }

    @Test
    fun `effects end 100ms before the video`() {
        val effect = track(durationMs = 1000)
        fun starts(vararg emphases: Int) =
            placeEffects(request(durationMs = 10_000, emphases = emphases.toList()), null, effect).map { it.startMs }
        assertEquals(listOf(8900), starts(8900))
        assertEquals(emptyList<Int>(), starts(8901))
    }

    @Test
    fun `values past the limits name their place`() {
        assertProblems(sampleSoundRequest)
        assertProblems(SoundPlanRequest("a".repeat(32), 60_000, 0, List(59) { 59_999 }, List(60) { 0 }))
        assertProblems(SoundPlanRequest("a", 1, -70, emptyList(), listOf(0)))
        assertProblems(sampleSoundRequest.copy(mood = null, narrationLufs = null))
        listOf("", "a".repeat(33), "Calm", "calm-", "차분").forEach { assertProblems(sampleSoundRequest.copy(mood = it), "mood") }
        listOf(0, 60_001).forEach { assertProblems(request(durationMs = it), "durationMs") }
        listOf(-71, 1).forEach { assertProblems(sampleSoundRequest.copy(narrationLufs = it), "narrationLufs") }
        assertProblems(request(1000, List(60) { 1 }, List(61) { 0 }), "transitionStartsMs", "emphasisStartsMs")
        assertProblems(
            request(1000, transitions = listOf(1, 0, 999, 1000), emphases = listOf(0, -1, 999, 1000)),
            "transitionStartsMs/1", "transitionStartsMs/3", "emphasisStartsMs/1", "emphasisStartsMs/3",
        )
    }

    /** 기준값은 이 코드가 아니라 규칙만 보고 따로 계산했다. 규칙을 바꾸려면 sound-plan-v2 로 올린다. */
    @Test
    fun `any change to the input changes the hash`() {
        val base = soundPlanInputHash(sampleSoundRequest)
        assertEquals("a85b2b53c3985917cced69d9c81b21c96af18ca5fd77f547ee2d7face0f640e4", base)
        val others = listOf(
            sampleSoundRequest.copy(mood = "bright"),
            sampleSoundRequest.copy(durationMs = 30_001),
            sampleSoundRequest.copy(narrationLufs = -17),
            sampleSoundRequest.copy(mood = null),
            sampleSoundRequest.copy(narrationLufs = null),
            sampleSoundRequest.copy(mood = null, narrationLufs = null),
            sampleSoundRequest.copy(transitionStartsMs = listOf(5000)),
            sampleSoundRequest.copy(emphasisStartsMs = listOf(8001)),
            // 옆 목록으로 옮긴 값도 다르다
            sampleSoundRequest.copy(transitionStartsMs = listOf(5000), emphasisStartsMs = listOf(12_000, 8000)),
        )
        assertEquals(others.size + 1, (others.map(::soundPlanInputHash) + base).toSet().size)
    }

    /** 음악은 -40 dB 까지 낮출 수 있다. 모자란 크기를 모르거나 그보다 더 낮춰야 하면 음악을 뺀다. */
    @ParameterizedTest
    @CsvSource(
        "-16, -14, 0.1, -17", "-16, -14, 3.0, -19", "-16, -14, 3.01, -20", "-16, -14, 26, -42", "-16, -14, 26.1, ", "-16, -40, 0.1, ",
        "-16, -14, , ", "-70, 0, 1, ",
    )
    fun `music that buries a voice is lowered by the whole shortage`(narration: Int, gainDb: Int, shortLu: Double?, lowered: Int?) {
        val request = sampleSoundRequest.copy(narrationLufs = narration)
        val music = PlannedSound(high, low, 0, 60_000, gainDb)
        assertEquals(request.copy(narrationLufs = lowered), request.quieter(music, shortLu))
    }

    private fun assertProblems(request: SoundPlanRequest, vararg names: String) =
        assertEquals(names.toSet(), request.problems().keys)

    private fun request(durationMs: Int, transitions: List<Int> = emptyList(), emphases: List<Int> = emptyList()) =
        SoundPlanRequest("calm", durationMs, -16, transitions, emphases)

    private fun at(second: Long): Instant = Instant.ofEpochSecond(second)

    private fun track(
        id: UUID = UUID.randomUUID(),
        durationMs: Int = 60_000,
        createdAt: Instant = Instant.EPOCH,
        purpose: EffectPurpose? = null,
    ) = AudioTrack(
        id = id, channelId = UUID.randomUUID(), assetId = UUID.randomUUID(),
        kind = if (purpose == null) AudioTrackKind.MUSIC else AudioTrackKind.EFFECT, title = "소리",
        mood = null, bpm = null, loudnessLufs = null, effectPurpose = purpose, durationMs = durationMs,
        sourceMode = SourceMode.MANUAL_IMPORT, createdAt = createdAt, rights = null,
    )
}
