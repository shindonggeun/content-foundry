package foundry

import foundry.support.readTopicManifest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TopicManifestTest {
    @Test
    fun `manifest matches the workflow design`() {
        val jobs = listOf(
            "discovery", "research", "verify", "text", "asset", "speech",
            "caption", "visual-qa", "render", "publish", "analytics",
        ).map { "job.$it.v1" }
        val topics = readTopicManifest()
        assertEquals((jobs + listOf("workflow.events.v1", "workflow.notifications.v1")).toSet(), topics.keys)
        assertEquals(setOf(604_800_000L), topics.values.toSet())
    }
}
