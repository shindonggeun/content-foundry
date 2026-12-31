package foundry.domainlayer.channel.domain.model

import foundry.support.Contracts
import foundry.support.defaultSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ProductionSettingsRulesTest {
    @Test
    fun `presets and modes match the renderer and the contract`() {
        val presets = Contracts.dir.resolveSibling("workers/render/src/caption-presets.json")
        assertEquals(Contracts.json.readTree(presets).values().map { it["id"].asString() }.toSet(), CAPTION_PRESET_IDS)
        val modes = Contracts.openApi.at("/components/schemas/ProductionMode/enum").values().map { it.asString() }
        assertEquals(modes, ProductionMode.entries.map { it.name })
    }

    @Test
    fun `only registered presets and voices are accepted`() {
        assertEquals(emptySet<String>(), defaultSettings.problems().keys, "음색은 고르지 않아도 된다")
        val registered = defaultSettings.copy(voiceId = "fake-ko", captionPresetId = "test-outline")
        assertEquals(emptySet<String>(), registered.problems().keys)
        val unknown = defaultSettings.copy(voiceId = "fake-en", captionPresetId = "test")
        assertEquals(setOf("voiceId", "captionPresetId"), unknown.problems().keys)
    }

    /** P3-34, P3-35. 고른 적이 없으면 음색 유무로 읽고, 앱이 만들 음색이 없을 때만 승인을 막는다. */
    @ParameterizedTest
    @CsvSource(
        nullValues = ["-"],
        value = [
            "-, -, SCENE_VIDEO, true",
            "-, fake-ko, APP_SPEECH, true",
            "-, gone-ko, APP_SPEECH, false",
            "SCENE_VIDEO, -, SCENE_VIDEO, true",
            "SCENE_VIDEO, fake-ko, SCENE_VIDEO, true",
            "SCENE_VIDEO, gone-ko, SCENE_VIDEO, true",
            "APP_SPEECH, -, APP_SPEECH, false",
            "APP_SPEECH, fake-ko, APP_SPEECH, true",
            "APP_SPEECH, gone-ko, APP_SPEECH, false",
        ],
    )
    fun `voice source comes from the choice and then from the voice`(
        chosen: VoiceSource?, voiceId: String?, source: VoiceSource, approvable: Boolean,
    ) {
        val values = defaultSettings.copy(chosenVoiceSource = chosen, voiceId = voiceId)
        assertEquals(source to approvable, values.voiceSource to (values.voiceProblem() == null))
        // 음색은 나중에 골라도 되므로 저장은 음성 방식을 보지 않는다
        assertEquals(if (voiceId == "gone-ko") setOf("voiceId") else emptySet(), values.problems().keys)
    }

    /** P3-36. 고른 적 없는 방식은 해석한 값으로 견주고, 장면 영상의 목소리를 쓰면 음색은 보지 않는다. */
    @ParameterizedTest
    @CsvSource(
        nullValues = ["-"],
        value = [
            "-, -, SCENE_VIDEO, -, true",
            "-, -, SCENE_VIDEO, fake-ko, true",
            "-, fake-ko, APP_SPEECH, fake-ko, true",
            "SCENE_VIDEO, gone-ko, SCENE_VIDEO, fake-ko, true",
            "-, fake-ko, SCENE_VIDEO, fake-ko, false",
            "-, -, -, fake-ko, false",
            "APP_SPEECH, gone-ko, APP_SPEECH, fake-ko, false",
            "APP_SPEECH, -, APP_SPEECH, fake-ko, false",
        ],
    )
    fun `the voice is the same when its source and the voice that source uses are`(
        source: VoiceSource?, voiceId: String?, otherSource: VoiceSource?, otherVoiceId: String?, same: Boolean,
    ) {
        val values = defaultSettings.copy(chosenVoiceSource = source, voiceId = voiceId)
        // 목소리와 관계없는 값은 달라도 된다
        val other = defaultSettings.copy(chosenVoiceSource = otherSource, voiceId = otherVoiceId, targetSceneCount = 9)
        assertEquals(same to same, values.hasSameVoice(other) to other.hasSameVoice(values))
        assertFalse(values.hasSameVoice(null))
    }

    @ParameterizedTest
    @CsvSource("30, 10, true", "30, 11, false", "60, 4, true", "60, 3, false")
    fun `scenes average between 3 and 15 seconds`(duration: Int, scenes: Int, accepted: Boolean) {
        val problems = defaultSettings.copy(targetDurationSeconds = duration, targetSceneCount = scenes).problems()
        assertEquals(if (accepted) emptySet() else setOf("targetSceneCount"), problems.keys)
    }
}
