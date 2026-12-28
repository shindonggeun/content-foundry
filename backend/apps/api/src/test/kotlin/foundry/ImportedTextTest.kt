package foundry

import foundry.application.conversation.importedProblem
import foundry.application.conversation.normalizeImported
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** P2-13: 가져온 글에서 고치는 것과 거절하는 것. */
class ImportedTextTest {
    @Test
    fun `only the leading BOM and line endings change`() {
        // 가족 이모지는 폭 없는 글자로 잇는다
        val kept = "\uFEFF 앞\t표\u00A0한칸 \uD83D\uDC68\u200D\uD83D\uDC67\uFE0F\u200B\u2065 뒤 \n"
        assertEquals(kept, normalizeImported("\uFEFF$kept"), "BOM 은 하나만 뺀다")
        assertEquals("가\n나\n다\n\n라", normalizeImported("가\r\n나\r다\r\n\r라"))
        assertNull(importedProblem(normalizeImported("\uFEFF$kept")))
    }

    @Test
    fun `length counts code points after line endings are fixed`() {
        val longest = "\uD83C\uDFAC".repeat(100_000)
        assertNull(importedProblem(longest))
        assertNull(importedProblem(normalizeImported("가\r\n".repeat(50_000))))
        assertEquals("줄바꿈을 맞춘 뒤 100000자까지입니다. 지금 100001자입니다", importedProblem(longest + "a"))
    }

    @Test
    fun `characters that cannot be stored or seen are named with their line`() {
        listOf(
            "\u0000" to "U+0000", "\u001B" to "U+001B", "\u0085" to "U+0085",
            "\uD83C" to "U+D83C", "\uDFAC" to "U+DFAC",
            "\u202A" to "U+202A", "\u202E" to "U+202E", "\u2066" to "U+2066", "\u2069" to "U+2069",
            "\uDB40\uDC00" to "U+E0000", "\uDB40\uDC41" to "U+E0041", "\uDB40\uDC7F" to "U+E007F",
        ).forEach { (character, code) ->
            val problem = importedProblem("비밀 첫 줄\n\t둘째 ${character}줄")
            assertEquals("2번째 줄에 받지 않는 글자 $code 가 있습니다", problem)
            assertFalse("비밀" in problem!! || character in problem)
        }
    }

    /** 전각 공백은 ASCII 만 보면 글로 보인다. DB 는 공백만 있는 답변의 완료를 거절한다. */
    @ParameterizedTest
    @ValueSource(strings = ["", " \n\t", "\u3000\u00A0"])
    fun `blank text is refused`(text: String) = assertEquals("글이 없습니다", importedProblem(text))
}
