package foundry.domainlayer.render.application.service

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.render.domain.model.FinalScene
import foundry.domainlayer.render.domain.model.PlacedCaption
import foundry.domainlayer.render.domain.model.RenderInput
import foundry.domainlayer.render.domain.model.TimelineProblem
import foundry.domainlayer.render.domain.model.TimelineRejectedException
import foundry.domainlayer.render.domain.model.timelineWithClipVoices
import foundry.domainlayer.render.domain.model.timelineWithNarration
import foundry.domainlayer.speech.domain.model.CaptionCue
import foundry.domainlayer.speech.domain.model.NarrationAudio
import foundry.domainlayer.speech.domain.model.NarrationTiming
import foundry.domainlayer.speech.domain.model.TimedCaption
import foundry.domainlayer.speech.domain.model.TimedScene
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

/** 만든 JSON 을 `workers/render/tests/final-timeline.test.ts` 도 읽어, 렌더가 받는 입력인지 본다. */
class FinalTimelineTest {
    @Test
    fun `장면 영상의 목소리로 만드는 타임라인은 승인한 길이와 문구를 따른다`() {
        val scenes = listOf(
            scene(1, 5_000, "바다 밑\n케이블", clip(11, 5_400), voiceChecked = true),
            // 자막 세 줄은 한 화면에 들어가지 않아 읽기의 글자 수(4, 2, 2)대로 나눈다
            scene(2, 4_000, "수리선\n도착\n끝", clip(12, 4_000), voiceChecked = true, narration = "수리선이\n도착\n끝."),
        )
        val timeline = timelineWithClipVoices(scenes, "default")
        assertEquals(
            listOf(
                PlacedCaption(0, 5_000, "바다 밑\n케이블"), PlacedCaption(5_000, 7_000, "수리선"),
                PlacedCaption(7_000, 8_000, "도착"), PlacedCaption(8_000, 9_000, "끝"),
            ),
            timeline.captions,
        )
        assertMatchesFixture("final-timeline-clip-voices", timeline.toJson())
    }

    @Test
    fun `앱 음성으로 만드는 타임라인은 음성의 길이를 따르고 영상의 소리를 쓰지 않는다`() {
        val scenes = listOf(
            scene(1, 5_000, "바다 밑\n케이블", image(11)),
            // 영상에 확인한 목소리가 있어도 겹쳐 넣지 않는다
            scene(2, 1_000, "끝", clip(12, 1_100), voiceChecked = true),
        )
        assertMatchesFixture("final-timeline-narration", timelineWithNarration(scenes, narration(2_069, 3_093), "test-outline").toJson())
    }

    @Test
    fun `같은 파일을 두 장면이 쓰면 한 번만 적는다`() {
        val image = image(11)
        val scenes = listOf(scene(1, 5_000, "하나", image), scene(2, 1_000, "둘", image))
        val timeline = timelineWithNarration(scenes, narration(2_069, 3_093), "default")
        assertEquals(listOf(id(11), id(21), id(22)), timeline.files.map { it.assetId })
    }

    @Test
    fun `목소리를 확인하지 않은 장면이 하나라도 있으면 장면 번호와 이유를 모두 알린다`() {
        val unchecked = "목소리를 듣고 확인한 장면 영상이 아닙니다"
        assertRejected(
            TimelineProblem(1, unchecked),
            TimelineProblem(2, unchecked),
            TimelineProblem(3, "장면에 쓸 그림이나 영상이 없습니다"),
            TimelineProblem(4, "영상이 900ms로 장면 1000ms보다 짧습니다"),
        ) {
            timelineWithClipVoices(
                listOf(
                    scene(1, 1_000, "하나", clip(11, 1_000)), scene(2, 1_000, "둘", image(12), voiceChecked = true),
                    scene(3, 1_000, "셋", null), scene(4, 1_000, "넷", clip(14, 900), voiceChecked = true),
                    scene(5, 1_000, "다섯", clip(15, 1_000), voiceChecked = true),
                ),
                "default",
            )
        }
    }

    @Test
    fun `렌더가 거절할 배치는 만들지 않는다`() {
        fun clips(vararg scenes: FinalScene) = { timelineWithClipVoices(scenes.toList(), "default"); Unit }
        fun voiced(approvedMs: Int, caption: String) = scene(1, approvedMs, caption, clip(11, 60_000), voiceChecked = true)
        assertRejected(TimelineProblem(null, "장면은 1~60개여야 합니다. 지금 0개입니다"), block = clips())
        assertRejected(
            TimelineProblem(null, "장면은 1~60개여야 합니다. 지금 61개입니다"), block = clips(*Array(61) { voiced(500, "말") }),
        )
        assertRejected(
            TimelineProblem(null, "영상이 60001ms로 60000ms를 넘습니다"), block = clips(voiced(60_000, "하나"), voiced(1, "둘")),
            alsoAllowed = TimelineProblem(2, "자막이 보이는 시간이 한 프레임보다 짧습니다"),
        )
        assertRejected(
            TimelineProblem(1, "자막 1: 자막은 한 줄에 1~22자, 최대 두 줄입니다"), block = clips(voiced(1_000, "가".repeat(23))),
        )
        assertRejected(
            TimelineProblem(1, "자막 2: 자막은 한 줄에 1~22자, 최대 두 줄입니다"), block = clips(voiced(1_000, "하나\n\n셋")),
        )
        val webp = file(11, AssetKind.IMAGE, "webp", null)
        assertRejected(TimelineProblem(1, "렌더가 받지 않는 파일입니다: IMAGE webp")) {
            timelineWithNarration(listOf(scene(1, 1_000, "하나", webp), scene(2, 1_000, "둘", image(12))), narration(2_069, 3_093), "default")
        }
    }

    @Test
    fun `음성에 맞춰 늘어난 장면보다 짧은 영상을 알린다`() {
        val scenes = listOf(scene(1, 1_000, "하나", clip(11, 2_068)), scene(2, 1_000, "둘", clip(12, 1_024)))
        assertRejected(TimelineProblem(1, "영상이 2068ms로 장면 2069ms보다 짧습니다")) {
            timelineWithNarration(scenes, narration(2_069, 3_093), "default")
        }
    }

    @Test
    fun `다른 대본의 음성은 받지 않는다`() {
        val scenes = listOf(scene(2, 1_000, "둘", image(12)), scene(1, 1_000, "하나", image(11)))
        assertThrows(IllegalArgumentException::class.java) { timelineWithNarration(scenes, narration(2_069, 3_093), "default") }
    }

    private fun assertRejected(vararg problems: TimelineProblem, alsoAllowed: TimelineProblem? = null, block: () -> Unit) {
        val found = assertThrows(TimelineRejectedException::class.java) { block() }.problems
        assertEquals(problems.toList(), found - setOfNotNull(alsoAllowed))
    }

    private fun assertMatchesFixture(name: String, timeline: String) {
        val actual = Contracts.json.readTree(timeline)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema("timeline.schema.json"), actual))
        val fixture = Contracts.dir.resolveSibling("workers/render/tests/fixtures/$name.json")
        assertEquals(Contracts.json.readTree(fixture), actual)
    }

    /** 두 장면에 줄 음성을 하나씩 넣는다. 둘째 음성은 상업 이용이 안 된다. */
    private fun narration(firstEnd: Int, end: Int): NarrationTiming {
        fun voice(n: Int, durationMs: Int, commercialUse: Boolean) = NarrationAudio(
            "line-$n", "fake-ko", "말", SourceMode.OFFICIAL_API, commercialUse, id(20 + n), durationMs, "b".repeat(64), RightsStatus.CLEARED,
        )
        return NarrationTiming(
            listOf(
                TimedCaption(CaptionCue(1, 0, firstEnd, "바다 밑\n케이블"), voice(1, firstEnd - 34, commercialUse = true)),
                TimedCaption(CaptionCue(2, firstEnd, end, "끝"), voice(2, end - firstEnd - 34, commercialUse = false)),
            ),
            listOf(TimedScene(id(1), 0, firstEnd, 5_000), TimedScene(id(2), firstEnd, end, 1_000)),
        )
    }

    private fun scene(
        n: Int, approvedMs: Int, caption: String, visual: RenderInput?, voiceChecked: Boolean = false, narration: String = caption,
    ) = FinalScene(id(n), approvedMs, caption, narration, visual, voiceChecked)

    private fun clip(n: Int, durationMs: Int) = file(n, AssetKind.VIDEO, "mp4", durationMs)

    private fun image(n: Int) = file(n, AssetKind.IMAGE, "png", null)

    private fun file(n: Int, kind: AssetKind, extension: String, durationMs: Int?) = RenderInput(
        id(n), kind, FinalKey(id(99), id(n), extension), "a".repeat(64), 1, durationMs, SourceMode.MANUAL_IMPORT, RightsStatus.REVIEW_REQUIRED,
    )

    private fun id(n: Int) = UUID(0, n.toLong())
}
