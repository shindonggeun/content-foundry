package foundry.domainlayer.render.domain.model

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.render.domain.model.TimelineProblemCode.CAPTION_INVALID
import foundry.domainlayer.render.domain.model.TimelineProblemCode.INPUT_FILE_UNUSABLE
import foundry.domainlayer.render.domain.model.TimelineProblemCode.SCENE_COUNT_INVALID
import foundry.domainlayer.render.domain.model.TimelineProblemCode.SCENE_VIDEO_SHORT
import foundry.domainlayer.render.domain.model.TimelineProblemCode.SCENE_VISUAL_MISSING
import foundry.domainlayer.render.domain.model.TimelineProblemCode.SCENE_VOICE_UNCHECKED
import foundry.domainlayer.render.domain.model.TimelineProblemCode.TOO_MANY_FILES
import foundry.domainlayer.render.domain.model.TimelineProblemCode.VIDEO_TOO_LONG
import foundry.domainlayer.speech.domain.model.CaptionCue
import foundry.domainlayer.speech.domain.model.NarrationTiming
import foundry.domainlayer.speech.domain.model.TimedCaption
import foundry.domainlayer.speech.domain.model.TimedScene
import foundry.support.TimelineSamples.clip
import foundry.support.TimelineSamples.clipVoiceScenes
import foundry.support.TimelineSamples.file
import foundry.support.TimelineSamples.id
import foundry.support.TimelineSamples.image
import foundry.support.TimelineSamples.narration
import foundry.support.TimelineSamples.scene
import foundry.support.TimelineSamples.voice
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class FinalTimelineTest {
    @Test
    fun `장면 영상의 목소리로 만들면 승인한 길이와 문구를 따른다`() {
        val timeline = timelineWithClipVoices(clipVoiceScenes(), "default")
        assertEquals(listOf(0 to 5_000, 5_000 to 9_000), timeline.scenes.map { it.startMs to it.endMs })
        assertEquals(
            listOf(
                PlacedCaption(0, 5_000, "바다 밑\n케이블"), PlacedCaption(5_000, 7_000, "수리선"),
                PlacedCaption(7_000, 8_000, "도착"), PlacedCaption(8_000, 9_000, "끝"),
            ),
            timeline.captions,
        )
    }

    @Test
    fun `읽기와 줄 수가 다르면 자막의 글자 수로 나눈다`() {
        val scene = scene(1, 4_000, "바다\n밑\n끝", clip(11, 4_000), voiceChecked = true, narration = "바다 밑에서 끝납니다")
        assertEquals(listOf(0, 2_000, 3_000), timelineWithClipVoices(listOf(scene), "default").captions.map { it.startMs })
    }

    @Test
    fun `같은 파일을 두 장면이 쓰면 한 번만 적는다`() {
        val scenes = listOf(scene(1, 5_000, "하나", image(11)), scene(2, 1_000, "둘", image(11)))
        assertEquals(listOf(id(11), id(21), id(22)), timelineWithNarration(scenes, narration(), "default").files.map { it.assetId })
    }

    @Test
    fun `목소리를 확인하지 않은 장면이 하나라도 있으면 장면 번호와 이유를 모두 알린다`() {
        val unchecked = "목소리를 듣고 확인한 장면 영상이 아닙니다"
        val scenes = listOf(
            scene(1, 1_000, "하나", clip(11, 1_000)), scene(2, 1_000, "둘", image(12), voiceChecked = true),
            scene(3, 1_000, "셋", null), scene(4, 1_000, "넷", clip(14, 900), voiceChecked = true),
            scene(5, 1_000, "다섯", clip(15, 1_000), voiceChecked = true),
        )
        assertRejected(
            TimelineProblem(1, SCENE_VOICE_UNCHECKED, unchecked), TimelineProblem(2, SCENE_VOICE_UNCHECKED, unchecked),
            TimelineProblem(3, SCENE_VISUAL_MISSING, "장면에 쓸 그림이나 영상이 없습니다"),
            TimelineProblem(4, SCENE_VIDEO_SHORT, "영상이 900ms로 장면 1000ms보다 짧습니다"),
        ) { timelineWithClipVoices(scenes, "default") }
    }

    @Test
    fun `장면 수와 전체 길이의 한도를 넘기지 않는다`() {
        assertRejected(TimelineProblem(null, SCENE_COUNT_INVALID, "장면은 1~60개여야 합니다. 지금 0개입니다")) { voiced() }
        assertEquals(60, voiced(*Array(60) { 1_000 to "말" }).scenes.size)
        assertRejected(TimelineProblem(null, SCENE_COUNT_INVALID, "장면은 1~60개여야 합니다. 지금 61개입니다")) { voiced(*Array(61) { 500 to "말" }) }
        assertRejected(TimelineProblem(null, VIDEO_TOO_LONG, "영상이 60034ms로 60000ms를 넘습니다")) { voiced(60_000 to "하나", 34 to "둘") }
    }

    /** 장면 60개와 줄 200개의 상한을 지켜도 파일은 200개를 넘을 수 있다. */
    @Test
    fun `파일 수의 한도를 넘기지 않는다`() {
        fun build(lines: Int, pending: Int = 0): FinalTimeline {
            val captions = List(lines) { TimedCaption(CaptionCue(it + 1, it * 300, it * 300 + 300, "말"), voice(100 + it, 260)) }
            val ends = List(60) { if (it == 59) lines * 300 else (it + 1) * 300 }
            val timing = NarrationTiming(captions, ends.mapIndexed { i, end -> TimedScene(id(i), i * 300, end, 300) })
            val scenes = List(60) {
                if (it < pending) FinalScene(id(it), 300, "말", "말", visual = null, maxGeneratedMs = 300) else scene(it, 300, "말", image(400 + it))
            }
            return timelineWithNarration(scenes, timing, "default")
        }
        assertEquals(200, build(140).files.size)
        assertRejected(TimelineProblem(null, TOO_MANY_FILES, "파일은 200개까지입니다. 지금 201개입니다")) { build(141) }
        // 앞으로 만들 영상도 파일이다
        assertEquals(190, build(140, pending = 10).files.size)
        assertRejected(TimelineProblem(null, TOO_MANY_FILES, "파일은 200개까지입니다. 지금 201개입니다")) { build(141, pending = 10) }
    }

    @Test
    fun `쓸 수 없는 자막을 장면과 자막의 번호로 모두 알린다`() {
        val invalid = "자막은 한 줄에 1~22자, 최대 두 줄입니다"
        assertRejected(TimelineProblem(1, CAPTION_INVALID, "자막 1: $invalid"), TimelineProblem(2, CAPTION_INVALID, "자막 2: $invalid")) {
            voiced(1_000 to "가".repeat(23), 1_000 to "하나\n\n셋")
        }
        val short = "보이는 시간이 한 프레임보다 짧습니다"
        assertRejected(*Array(3) { TimelineProblem(1, CAPTION_INVALID, "자막 ${it + 1}: $short") }) { voiced(99 to "하\n나\n둘") }
        assertEquals(3, voiced(102 to "하\n나\n둘").captions.size)
    }

    @Test
    fun `렌더가 받지 않는 파일과 길이를 모르는 영상을 알린다`() {
        fun rejected(code: TimelineProblemCode, reason: String, visual: RenderInput) = assertRejected(TimelineProblem(1, code, reason)) {
            timelineWithNarration(listOf(scene(1, 1_000, "하나", visual), scene(2, 1_000, "둘", image(12))), narration(), "default")
        }
        rejected(INPUT_FILE_UNUSABLE, "렌더가 받지 않는 파일입니다: IMAGE webp", file(11, AssetKind.IMAGE, "webp", null))
        rejected(INPUT_FILE_UNUSABLE, "렌더가 받지 않는 파일입니다: AUDIO wav", file(11, AssetKind.AUDIO, "wav", 5_000))
        rejected(INPUT_FILE_UNUSABLE, "영상의 길이를 알 수 없습니다", file(11, AssetKind.VIDEO, "mp4", null))
        // 음성에 맞춰 1,000ms 에서 늘어난 장면이다
        rejected(SCENE_VIDEO_SHORT, "영상이 2068ms로 장면 2069ms보다 짧습니다", clip(11, 2_068))
    }

    /** 음성에 맞춰 늘어난 길이로 잰다. 접수의 판정에만 쓰므로 배치에는 자리가 없다. */
    @Test
    fun `앞으로 만들 장면은 만들 수 있는 길이만 본다`() {
        fun build(maxGeneratedMs: Int?) = timelineWithNarration(
            listOf(FinalScene(id(1), 1_000, "하나", "하나", visual = null, maxGeneratedMs = maxGeneratedMs), scene(2, 1_000, "둘", image(12))),
            narration(), "default",
        )
        assertEquals(listOf(id(12)), build(2_069).scenes.map { it.assetId })
        val tooLong = "장면 2069ms가 앱이 만들 수 있는 영상 2068ms보다 깁니다. 영상을 연결해야 합니다"
        assertRejected(TimelineProblem(1, SCENE_VISUAL_MISSING, tooLong)) { build(2_068) }
        assertRejected(TimelineProblem(1, SCENE_VISUAL_MISSING, "장면에 쓸 그림이나 영상이 없습니다")) { build(null) }
    }

    @Test
    fun `다른 대본의 음성은 받지 않는다`() {
        val scenes = listOf(scene(2, 1_000, "둘", image(12)), scene(1, 1_000, "하나", image(11)))
        assertThrows(IllegalArgumentException::class.java) { timelineWithNarration(scenes, narration(), "default") }
    }

    /** 장면마다 길이와 자막. 화면은 목소리를 확인한 60초 영상 하나다. */
    private fun voiced(vararg scenes: Pair<Int, String>) = timelineWithClipVoices(
        scenes.mapIndexed { index, (approvedMs, caption) -> scene(index, approvedMs, caption, clip(500, 60_000), voiceChecked = true) },
        "default",
    )

    private fun assertRejected(vararg problems: TimelineProblem, build: () -> Unit) =
        assertEquals(problems.toList(), assertThrows(TimelineRejectedException::class.java) { build() }.problems)
}
