package foundry

import foundry.application.channel.CAPTION_PRESET_IDS
import foundry.application.channel.ProductionMode
import foundry.support.Contracts
import foundry.support.defaultSettings
import org.junit.jupiter.api.Assertions.assertEquals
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

    @ParameterizedTest
    @CsvSource("30, 10, true", "30, 11, false", "60, 4, true", "60, 3, false")
    fun `scenes average between 3 and 15 seconds`(duration: Int, scenes: Int, accepted: Boolean) {
        val problems = defaultSettings.copy(targetDurationSeconds = duration, targetSceneCount = scenes).problems()
        assertEquals(if (accepted) emptySet() else setOf("targetSceneCount"), problems.keys)
    }
}
