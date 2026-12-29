package foundry

import foundry.application.conversation.Message
import foundry.application.conversation.contextWindow
import foundry.application.conversation.titleOf
import foundry.domainlayer.text.domain.model.TextRole
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** 공급사에 보낼 앞 메시지를 고르는 규칙과 자동 제목. */
class ContextWindowTest {
    @Test
    fun `turns are sent oldest first and the new message is last`() {
        val sent = window("새 질문", "질문1" to "답1", "질문2" to "답2")
        assertEquals(listOf("질문1", "답1", "질문2", "답2", "새 질문"), sent)
        assertEquals(listOf("새 질문"), window("새 질문"))
    }

    @Test
    fun `roles alternate`() {
        val roles = contextWindow(history("질문" to "답"), "새 질문").map { it.role }
        assertEquals(listOf(TextRole.USER, TextRole.ASSISTANT, TextRole.USER), roles)
    }

    @Test
    fun `turns without an answer are left out and older ones still fit`() =
        assertEquals(listOf("질문1", "답1", "새 질문"), window("새 질문", "질문1" to "답1", "실패한 질문" to ""))

    /** 새 메시지까지 40,000자. 넘는 턴에서 멈추므로 그보다 오래된 짧은 턴도 넣지 않는다. */
    @Test
    fun `the first turn that does not fit ends the window`() {
        val exact = "가".repeat(39_990) to "답"
        assertEquals(3, window("1".repeat(9), exact).size)
        assertEquals(1, window("1".repeat(10), exact).size)
        assertEquals(listOf("질문3", "답3", "새 질문"), window("새 질문", "질문1" to "답1", "나".repeat(40_000) to "답2", "질문3" to "답3"))
    }

    @Test
    fun `length counts code points`() =
        assertEquals(3, window("1".repeat(10), "\uD83C\uDFAC".repeat(39_980) to "답").size)

    @Test
    fun `title is the start of the first line`() {
        assertEquals("첫 줄", titleOf("\n \n\t첫 줄 \n둘째 줄"))
        assertEquals("표 제목", titleOf("표\t제목"))
        assertEquals("\uD83C\uDFAC".repeat(50), titleOf("\uD83C\uDFAC".repeat(51)))
    }

    private fun window(text: String, vararg turns: Pair<String, String>) =
        contextWindow(history(*turns), text).map { it.text }

    /** 최근 것부터. */
    private fun history(vararg turns: Pair<String, String>): List<Message> = turns
        .flatMap { (question, answer) -> listOf(TextRole.USER to question, TextRole.ASSISTANT to answer) }
        .mapIndexed { index, (role, text) -> Message(UUID.randomUUID(), index + 1, role, text, Instant.EPOCH, answer = null) }
        .reversed()
}
