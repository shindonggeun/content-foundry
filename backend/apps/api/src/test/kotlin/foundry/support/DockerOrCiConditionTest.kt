package foundry.support

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DockerOrCiConditionTest {
    @Test
    fun `CI never skips container tests`() {
        assertFalse(DockerOrCiCondition.evaluate("true") { false }.isDisabled)
    }

    @Test
    fun `local run depends on Docker`() {
        assertFalse(DockerOrCiCondition.evaluate(null) { true }.isDisabled)
        assertTrue(DockerOrCiCondition.evaluate(null) { false }.isDisabled)
        assertTrue(DockerOrCiCondition.evaluate("false") { false }.isDisabled)
    }
}
