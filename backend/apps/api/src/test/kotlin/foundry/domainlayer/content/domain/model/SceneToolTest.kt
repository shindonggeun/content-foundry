package foundry.domainlayer.content.domain.model

import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.support.sampleDraft
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class SceneToolTest {
    private val selection = SceneTool(UUID.randomUUID(), VideoTool.MUSE, 0, 1)
    private val scene = sampleDraft.scenes.last()

    @Test
    fun `only supported lengths and manual tools can be chosen`() {
        assertEquals(VideoTool.entries.toSet(), videoTools.keys)
        for (info in videoTools.values) {
            assertEquals(info.manual, info.enabled)
            if (!info.enabled) {
                assertNotNull(info.problem(5000))
                continue
            }
            val min = checkNotNull(info.minDurationMs)
            val max = checkNotNull(info.maxDurationMs)
            assertNull(info.problem(min))
            assertNull(info.problem(max))
            assertNotNull(info.problem(min - 1))
            assertNotNull(info.problem(max + 1))
        }
    }

    @Test
    fun `prompt uses only the scene visual and fixed settings`() {
        val text = checkNotNull(selection.prompt(scene.copy(caption = "secret", narration = "localhost")).text)
        assertTrue(text.contains(checkNotNull(scene.videoPrompt)))
        assertTrue(text.contains("9:16, 7000 ms, no audio"))
        assertTrue("secret" !in text && "localhost" !in text)
        for (unsafe in listOf("http://internal", "10.0.0.1", "Bearer abc", "sk-secret", "service.local", "a".repeat(40))) {
            val blocked = selection.prompt(scene.copy(videoPrompt = unsafe))
            assertNull(blocked.text)
            assertNotNull(blocked.problem)
        }
    }
}
