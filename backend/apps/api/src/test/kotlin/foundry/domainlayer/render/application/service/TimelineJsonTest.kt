package foundry.domainlayer.render.application.service

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.audio.domain.model.PlannedSound
import foundry.domainlayer.audio.domain.model.SoundPlan
import foundry.domainlayer.render.domain.model.timelineWithClipVoices
import foundry.domainlayer.render.domain.model.timelineWithNarration
import foundry.support.Contracts
import foundry.support.TimelineSamples.clip
import foundry.support.TimelineSamples.clipVoiceScenes
import foundry.support.TimelineSamples.file
import foundry.support.TimelineSamples.id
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

    /** 실행기는 `music` 이 없는 것과 null 인 것을 구별한다. 같은 효과음을 여러 번 써도 파일은 한 번만 적는다. */
    @Test
    fun `소리 계획은 실행기가 읽는 필드만 적고 파일은 타임라인에 더한다`() {
        val song = file(31, AssetKind.AUDIO, "mp3", 60_000)
        val sweep = file(32, AssetKind.AUDIO, "wav", 800)
        val sounds = listOf(PlannedSound(id(41), song.assetId, 0, 60_000, -16), PlannedSound(id(42), sweep.assetId, 5_000, 800, -12))
        val plan = SoundPlan(id(1), id(2), id(3), 1, "hash", sounds[0], listOf(sounds[1]))
        assertEquals(
            """{"id":"${id(1)}","music":{"assetId":"${id(31)}","startMs":0,"durationMs":60000,"gainDb":-16},""" +
                """"effects":[{"assetId":"${id(32)}","startMs":5000,"durationMs":800,"gainDb":-12}]}""",
            plan.toJson(),
        )
        assertEquals("""{"id":"${id(1)}","music":null,"effects":[]}""", plan.copy(music = null, effects = emptyList()).toJson())

        val base = timelineWithClipVoices(clipVoiceScenes(), "default")
        val timeline = Contracts.json.readTree(base.withSounds(listOf(song, sweep, sweep)).toJson())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema("timeline.schema.json"), timeline))
        assertEquals(base.files.map { it.fileName } + listOf(song.fileName, sweep.fileName), timeline["assets"].values().map { it["file"].stringValue() })
        assertEquals(base.toJson(), base.withSounds(emptyList()).toJson())
    }

    private fun assertMatchesFixture(name: String, timeline: String) {
        val actual = Contracts.json.readTree(timeline)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema("timeline.schema.json"), actual))
        val fixture = Contracts.dir.resolveSibling("workers/render/tests/fixtures/$name.json")
        assertEquals(Contracts.json.readTree(fixture), actual)
    }
}
