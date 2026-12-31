package foundry.domainlayer.speech.domain.model

import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class NarrationTimingTest {
    private val voice = checkNotNull(SpeechVoice.find("fake-ko"))
    private val scenes = listOf(id(1), id(2))

    /** 첫 장면은 두 줄, 둘째 장면은 한 줄이다. */
    private val track = track(scenes[0] to "바다 밑\n케이블", scenes[0] to "수리선", scenes[1] to "끝")
    private val approved = mapOf(scenes[0] to 5_000, scenes[1] to 1_000)

    @Test
    fun `각 음성 뒤에 한 프레임을 두고 자막과 장면을 빈틈없이 잇는다`() {
        val timing = time(701, 1_300, 990)
        assertEquals(
            listOf(
                CaptionCue(1, 0, 735, "바다 밑\n케이블"), CaptionCue(2, 735, 2_069, "수리선"), CaptionCue(3, 2_069, 3_093, "끝"),
            ),
            timing.captions.map { it.cue },
        )
        assertEquals(listOf(TimedScene(scenes[0], 0, 2_069, 5_000), TimedScene(scenes[1], 2_069, 3_093, 1_000)), timing.scenes)
        // 짧은 음성은 승인한 장면을 줄이고, 긴 음성은 늘린다
        assertEquals(listOf(-2_931, 24), timing.scenes.map { it.extraMs })
        assertEquals(3_093, timing.durationMs)
    }

    /** 렌더는 자막의 시작을 프레임으로 올림해 음성을 재생한다(`workers/render/src/scene-video.tsx`). */
    @Test
    fun `올림으로 늦게 시작한 음성도 다음 음성과 영상 끝보다 먼저 끝난다`() {
        fun startFrame(ms: Int) = (ms * 30 + 999) / 1_000
        for (length in 1..200) {
            val timing = time(length, length + 7, length + 13)
            val limits = timing.captions.drop(1).map { it.cue.startMs } + timing.durationMs
            timing.captions.zip(limits).forEach { (caption, limit) ->
                assertTrue(startFrame(caption.cue.startMs) * 1_000 + caption.voice.durationMs * 30 <= startFrame(limit) * 1_000)
            }
        }
    }

    @Test
    fun `한 줄의 길이만 바뀌면 그 뒤의 시각만 밀린다`() {
        val before = time(700, 1_300, 1_000).captions
        val after = time(700, 1_500, 1_000).captions
        assertEquals(before[0], after[0])
        assertEquals(before[1].cue.startMs, after[1].cue.startMs)
        assertEquals(before[2].cue.run { copy(startMs = startMs + 200, endMs = endMs + 200) }, after[2].cue)
    }

    @Test
    fun `같은 문구를 두 번 읽으면 파일은 하나다`() {
        val repeated = track(scenes[0] to "네", scenes[1] to "네")
        val timing = timeNarration(repeated, approved, audios(repeated, 500, 500))
        assertEquals(2, timing.captions.size)
        assertEquals(1, timing.voices.size)
    }

    @Test
    fun `여유를 더해 정확히 60초까지 받는다`() {
        assertEquals(60_000, time(20_000, 20_000, 19_898).durationMs)
        assertEquals(listOf<Int?>(null, 3), rejected { time(20_000, 20_000, 19_899) }.map { it.captionNo })
        val problems = rejected { time(59_000, 1_000, 1_000) }
        assertEquals(listOf(null, 2, 3), problems.map { it.captionNo })
        assertTrue("61102ms" in problems[0].reason && "60068ms" in problems[1].reason, "$problems")
    }

    @Test
    fun `음성이 없거나 계획과 다른 줄을 모두 알린다`() {
        val audios = audios(track, 700, 700, 700)
        fun with(index: Int, change: NarrationAudio.() -> NarrationAudio) =
            audios + track.lines[index].lineKey.let { it to audios.getValue(it).change() }
        val broken = with(0) { copy(voiceId = "other-ko") } - track.lines[1].lineKey
        val problems = rejected { timeNarration(track, approved, broken) }
        assertEquals(listOf(1, 2), problems.map { it.captionNo })
        assertEquals(2, problems.map { it.reason }.toSet().size)
        assertEquals(listOf(3), rejected { timeNarration(track, approved, with(2) { copy(spokenText = "시작") }) }.map { it.captionNo })
    }

    @Test
    fun `장면 순서와 다르게 놓인 줄을 거절한다`() {
        val reversed = track(scenes[1] to "끝", scenes[0] to "처음")
        assertEquals(listOf(2, 1), rejected { timeNarration(reversed, approved, audios(reversed, 700, 700)) }.map { it.captionNo })
        val split = track(scenes[0] to "하나", scenes[1] to "둘", scenes[0] to "셋")
        assertEquals(listOf(2), rejected { timeNarration(split, approved, audios(split, 700, 700, 700)) }.map { it.captionNo })
    }

    /** 계산이 만들지 않는 시각도 렌더와 같은 규칙으로 막는다. */
    @Test
    fun `겹침 역순 짧은 자막 무음 바뀐 문구를 번호와 수치로 모두 알린다`() {
        val timing = time(700, 700, 700)
        val segments = track.lines.map { SpeechSegment(it.lineNo, it.displayText, it.spokenText) }
        assertEquals(emptyList<CaptionProblem>(), timing.problems(segments))
        fun problems(vararg cues: CaptionCue, from: NarrationTiming = timing) = NarrationTiming(
            from.captions.zip(cues) { caption, cue -> caption.copy(cue = cue) },
            listOf(TimedScene(scenes[0], 0, cues.last().endMs, 1)),
        ).problems(segments)
        val texts = track.lines.map { it.displayText }

        val overlapping = problems(CaptionCue(1, 0, 700, texts[0]), CaptionCue(2, 670, 699, texts[1]), CaptionCue(3, 300, 1_000, "다른 문구"))
        assertEquals(listOf<Int?>(2, 2, 3, 3, 2, 2), overlapping.map { it.captionNo })
        assertTrue("700ms로 자막 29ms" in overlapping[4].reason && "영상 끝 1000ms" in overlapping[5].reason, "$overlapping")
        listOf("670ms" to "700ms", "670ms" to "699ms").forEachIndexed { index, (a, b) ->
            assertTrue(a in overlapping[index].reason && b in overlapping[index].reason, "$overlapping")
        }
        // 여유가 없으면 자막보다 길지 않은 음성도 프레임 올림 때문에 영상 끝에서 잘린다
        val tight = problems(
            CaptionCue(1, 0, 700, texts[0]), CaptionCue(2, 700, 1_401, texts[1]), CaptionCue(3, 1_401, 2_091, texts[2]),
            from = time(700, 700, 690),
        )
        assertEquals(listOf(CaptionProblem(3, "1401ms에 시작한 690ms 음성이 영상 끝 2091ms에서 잘립니다")), tight)
        // 음성은 700ms 에 끝난다. 꼭 2초는 받는다
        fun gap(ms: Int) = problems(
            CaptionCue(1, 0, 700, texts[0]), CaptionCue(2, 700 + ms, 3_400 + ms, texts[1]), CaptionCue(3, 3_400 + ms, 6_100 + ms, texts[2]),
        )
        assertEquals(emptyList<CaptionProblem>(), gap(2_000))
        assertEquals(listOf(CaptionProblem(2, "700ms부터 2701ms까지 음성 없는 시간이 2000ms를 넘습니다")), gap(2_001))
    }

    @Test
    fun `상업 이용은 만든 조건과 지금의 권리를 함께 본다`() {
        val five = track(*(1..5).map { scenes[0] to "문구 $it" }.toTypedArray())
        val made = audios(five, 700, 700, 700, 700, 700)
        fun file(index: Int, commercialUse: Boolean, rights: RightsStatus) = five.lines[index].lineKey.let {
            it to made.getValue(it).copy(sourceMode = SourceMode.OFFICIAL_API, commercialUse = commercialUse, rightsStatus = rights)
        }
        val audios = mapOf(
            five.lines[0].lineKey to made.getValue(five.lines[0].lineKey).copy(rightsStatus = RightsStatus.CLEARED),
            file(1, commercialUse = false, RightsStatus.CLEARED),
            file(2, commercialUse = true, RightsStatus.REVIEW_REQUIRED),
            file(4, commercialUse = true, RightsStatus.CLEARED),
        )
        assertEquals(
            listOf(
                CommercialBlock(1, CommercialBlockReason.MOCK_VOICE), CommercialBlock(2, CommercialBlockReason.NOT_COMMERCIAL_PLAN),
                CommercialBlock(3, CommercialBlockReason.RIGHTS_NOT_CLEARED), CommercialBlock(4, CommercialBlockReason.NO_VOICE),
            ),
            commercialBlocks(five, audios),
        )
        // 권리를 확인해도 상업 불가 음성은 타임라인에 공개 가능으로 적지 않는다
        val rights = five.lines.mapNotNull { audios[it.lineKey]?.timelineRights }
        val blocked = RightsStatus.NOT_PUBLISHABLE
        assertEquals(listOf(blocked, blocked, RightsStatus.REVIEW_REQUIRED, RightsStatus.CLEARED), rights)
    }

    /**
     * 같은 파일을 `workers/render/tests/narration-timing.test.ts` 가 읽어 렌더 입력으로 받는지 본다.
     * 계산을 바꿔 여기서 실패하면 파일을 새 값으로 고치고 렌더 테스트도 돌린다.
     */
    @Test
    fun `렌더 테스트가 읽는 타임라인과 같은 시각을 낸다`() {
        val timing = time(701, 1_300, 990)
        fun file(id: Any, kind: String, extension: String, sha256: String, rights: Any) =
            mapOf("id" to "$id", "kind" to kind, "file" to "$id.$extension", "sha256" to sha256, "rightsStatus" to "$rights")
        val timeline = mapOf(
            "schemaVersion" to 1,
            "target" to mapOf("width" to 1080, "height" to 1920, "fps" to timing.fps, "durationMs" to timing.durationMs),
            "assets" to timing.voices.map {
                file(it.assetId, "AUDIO", "wav", it.sha256, it.timelineRights) + ("durationMs" to it.durationMs)
            } + file("picture", "IMAGE", "png", "0".repeat(64), RightsStatus.CLEARED),
            "tracks" to mapOf(
                "scenes" to timing.scenes.map { mapOf("startMs" to it.startMs, "endMs" to it.endMs, "assetId" to "picture") },
                "captions" to timing.captions.map { (cue, voice) ->
                    mapOf("startMs" to cue.startMs, "endMs" to cue.endMs, "text" to cue.text, "voiceAssetId" to "${voice.assetId}")
                },
            ),
        )
        val fixture = Contracts.dir.resolveSibling("workers/render/tests/fixtures/narration-timing.json")
        assertEquals(Contracts.json.readTree(fixture), Contracts.json.readTree(Contracts.json.writeValueAsString(timeline)))
    }

    private fun time(vararg durations: Int) = timeNarration(track, approved, audios(track, *durations))

    private fun rejected(block: () -> Unit): List<CaptionProblem> =
        assertThrows(NarrationTimingRejectedException::class.java) { block() }.problems

    private fun track(vararg lines: Pair<UUID, String>) = NarrationTrack(
        id(9), id(8), id(7), voice.id, null,
        lines.mapIndexed { index, (scene, text) -> NarrationLine.of(index + 1, scene, text, text, text, voice) },
    )

    private fun audios(track: NarrationTrack, vararg durations: Int): Map<String, NarrationAudio> =
        track.lines.zip(durations.toList()) { line, durationMs ->
            NarrationAudio(
                line.lineKey, voice.id, line.spokenText, SourceMode.MOCK, commercialUse = false, id(10 + line.lineNo), durationMs,
                "a".repeat(64), RightsStatus.NOT_PUBLISHABLE,
            )
        }.associateBy { it.lineKey }

    private fun id(no: Int) = UUID(0, no.toLong())
}
