package foundry.spike.chatgptplan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class MainTest {
    private val captured = ByteArrayOutputStream()
    private val out = PrintStream(captured, true, Charsets.UTF_8)
    private val output get() = captured.toString(Charsets.UTF_8)

    @Test
    fun `missing or unknown arguments print the usage`() {
        listOf(
            "", "unknown", "login now", "probe unknown", "probe stream web-search", "probe --model", "probe --model bad/slug",
            "probe --api-key x", "models --model x",
        ).forEach { line ->
            assertEquals(2, runCli(line.split(" ").filter { it.isNotEmpty() }, emptyMap(), out) { error("실행하면 안 된다") }, line)
        }
        assertTrue(output.contains("사용법"))
    }

    @Test
    fun `every command is refused in CI before the app is built`() {
        listOf("login", "status", "models", "probe", "refresh", "logout").forEach { command ->
            assertEquals(3, runCli(listOf(command), mapOf("CI" to "true"), out) { error("만들면 안 된다") })
        }
        assertTrue(output.contains("CI 에서는 실행하지 않습니다"))
    }

    @Test
    fun `unexpected exception message is not printed`() {
        assertEquals(1, runCli(listOf("status"), emptyMap(), out) { throw IllegalStateException("token canary") })
        assertFalse(output.contains("canary"))
        assertTrue(output.contains("IllegalStateException"))
    }
}
