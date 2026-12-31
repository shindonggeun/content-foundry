package foundry.domainlayer.render.application.service

import foundry.domainlayer.render.domain.model.timelineWithClipVoices
import foundry.domainlayer.render.domain.model.timelineWithNarration
import foundry.support.Contracts
import foundry.support.TimelineSamples.clip
import foundry.support.TimelineSamples.clipVoiceScenes
import foundry.support.TimelineSamples.image
import foundry.support.TimelineSamples.narration
import foundry.support.TimelineSamples.scene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 같은 파일을 `workers/render/tests/final-timeline.test.ts` 가 읽어 렌더가 받는 입력인지 본다. */
class TimelineJsonTest {
    @Test
    fun `장면 영상의 목소리로 만든 타임라인이 렌더 테스트의 파일과 같다`() =
        assertMatchesFixture("final-timeline-clip-voices", timelineWithClipVoices(clipVoiceScenes(), "default").toJson())

    /** 영상에 확인한 목소리가 있어도 앱 음성과 겹쳐 넣지 않는다. */
    @Test
    fun `앱 음성으로 만든 타임라인이 렌더 테스트의 파일과 같다`() {
        val scenes = listOf(scene(1, 5_000, "바다 밑\n케이블", image(11)), scene(2, 1_000, "끝", clip(12, 1_100), voiceChecked = true))
        assertMatchesFixture("final-timeline-narration", timelineWithNarration(scenes, narration(), "test-outline").toJson())
    }

    private fun assertMatchesFixture(name: String, timeline: String) {
        val actual = Contracts.json.readTree(timeline)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema("timeline.schema.json"), actual))
        val fixture = Contracts.dir.resolveSibling("workers/render/tests/fixtures/$name.json")
        assertEquals(Contracts.json.readTree(fixture), actual)
    }
}
