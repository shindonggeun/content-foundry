package foundry

import foundry.application.conversation.AnswerText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 받은 조각을 PostgreSQL 이 저장할 수 있는 글로 잇는다. */
class AnswerTextTest {
    private val text = AnswerText()

    @Test
    fun `pieces are joined and each append returns only what was added`() {
        assertEquals("안녕", text.append("안녕"))
        assertEquals("하세요\n", text.append("하세요\n"))
        assertEquals("안녕하세요\n", text.value)
    }

    @Test
    fun `nul is dropped`() {
        assertEquals("ab", text.append("a\u0000b\u0000"))
        assertEquals("", text.append("\u0000"))
        assertEquals("ab", text.value)
    }

    @Test
    fun `a surrogate pair split between pieces is kept together`() {
        assertEquals("영화", text.append("영화\uD83C"))
        assertEquals("영화", text.value)
        assertEquals("\uD83C\uDFAC!", text.append("\uDFAC!"))
        assertEquals("영화\uD83C\uDFAC!", text.value)
    }

    @Test
    fun `surrogates without a pair are dropped`() {
        assertEquals("ab", text.append("a\uDFACb\uD83C"))
        assertEquals("c", text.append("c"))
        assertEquals("d\uD83C\uDFAC", text.append("d\uD83C\uD83C\uDFAC\uD83C"))
        assertEquals("abcd\uD83C\uDFAC", text.value)
    }

    @Test
    fun `text over 100000 code points is cut`() {
        text.append("\uD83C\uDFAC".repeat(99_999))
        assertFalse(text.overflowed)
        assertEquals("가", text.append("가"))
        assertFalse(text.overflowed, "딱 맞으면 넘은 것이 아니다")
        assertEquals("", text.append("나"))
        assertTrue(text.overflowed)
        assertEquals(100_000, text.value.codePointCount(0, text.value.length))
    }

    /** DB 의 `~ '\S'` 가 공백으로 보는 글자다. */
    @Test
    fun `only whitespace counts as nothing`() {
        text.append(" \n\t\u3000")
        assertEquals("", text.value)
        text.append("가")
        assertEquals(" \n\t\u3000가", text.value)
    }
}
