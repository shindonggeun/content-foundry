package foundry

import foundry.application.conversation.AnswerFormat
import foundry.application.conversation.AnswerReason
import foundry.application.conversation.AnswerState
import foundry.application.conversation.ImportedFrom
import foundry.application.conversation.ManualAnswerService
import foundry.application.conversation.Question
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.global.error.ActionNotAllowedException
import foundry.global.idempotency.IdempotencyStore
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import foundry.support.FakeAuditStore
import foundry.support.MemoryConversationStore
import foundry.support.channelAccess
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/** P2-12, P2-14: 내보내는 범위와 가져오기의 권한. 저장과 잠금은 [ManualAnswerPostgresTest] 가 본다. */
class ManualAnswerServiceTest {
    private val store = MemoryConversationStore()
    private val creator = actor()
    private val conversation = store.add(creator.userId).id

    @ParameterizedTest
    @CsvSource("STOPPED,", "INTERRUPTED, RESPONSE_LOST")
    fun `answer that stopped halfway is an earlier message`(state: AnswerState, reason: AnswerReason?) {
        turn("첫 질문", "답")
        turn("끊긴 질문", "반쯤 받은 글", state, reason)
        val exported = export()
        assertNull(exported.question)
        assertTrue(exported.text.endsWith(" 이번 요청\n"))
        assertEquals(listOf("첫 질문", "답", "끊긴 질문", "반쯤 받은 글"), exported.text.earlier())
        assertEquals(0, exported.omittedMessages)
    }

    @Test
    fun `question stopped before any text is asked again`() {
        turn("첫 질문", "답")
        turn("중지한 질문", "", AnswerState.STOPPED)
        val exported = export()
        assertEquals("중지한 질문", exported.question)
        assertEquals(listOf("첫 질문", "답"), exported.text.earlier())
        assertEquals(0, exported.omittedMessages)
    }

    /** 공급사에 보낼 때처럼 최근 40개까지 본다. 답을 못 받은 마지막 질문의 묶음도 이 40개에 든다. */
    @ParameterizedTest
    @CsvSource("20, false, 40, 0", "21, false, 40, 2", "19, true, 38, 0", "20, true, 38, 2")
    fun `messages beyond the window are counted`(answered: Int, failed: Boolean, exportedMessages: Int, omitted: Int) {
        repeat(answered) { turn("질문 $it", "답 $it") }
        if (failed) turn("실패한 질문", "", AnswerState.FAILED, AnswerReason.NOT_CONNECTED)
        val exported = export()
        assertEquals("실패한 질문".takeIf { failed }, exported.question)
        assertEquals(exportedMessages, exported.text.earlier().size)
        assertEquals("답 ${answered - 1}", exported.text.earlier().last())
        assertEquals(omitted, exported.omittedMessages)
    }

    /** 본문을 읽기 전에 확인했어도 저장하기 직전에 다시 본다. */
    @Test
    fun `import checks the permission itself`() {
        assertThrows(ActionNotAllowedException::class.java) { import(service(), actor()) }
        assertThrows(ActionNotAllowedException::class.java) { import(service(ChannelRole.VIEWER), creator) }
        assertEquals(0, store.messagesOf(conversation).size)
    }

    private fun turn(question: String, answer: String, state: AnswerState = AnswerState.COMPLETED, reason: AnswerReason? = null) {
        val turn = store.appendTurn(store.lock(conversation), Question(question, "제목", template = null), TextProvider.FAKE, "model", omittedMessages = 0)
        store.finish(turn.answer.id, state, reason, answer)
    }

    private fun export() = service().export(creator, conversation, AnswerFormat.TEXT)

    private fun import(service: ManualAnswerService, actor: Actor) = service.importAnswer(
        actor, conversation, ImportedFrom.OTHER, "질문", "답", AnswerFormat.TEXT,
        IdempotentRequest("importAnswer", "key-00000001", "hash"), "trace",
    )

    private fun service(role: ChannelRole = ChannelRole.EDITOR) = ManualAnswerService(
        channelAccess(role), IdempotentRequests(unused), TransactionOperations.withoutTransaction(), store, FakeAuditStore(),
    )

    private fun actor() = Actor(UUID.randomUUID(), "someone", admin = false)

    /** 앞 대화로 들어간 글. 시험의 글은 모두 한 줄이다. */
    private fun String.earlier() = lines().zipWithNext().filter { " 앞 대화 · " in it.first }.map { it.second }

    private val unused = object : IdempotencyStore {
        override fun claim(id: UUID, scope: RequestScope, request: IdempotentRequest) = error("쓰지 않는다")
        override fun find(scope: RequestScope, request: IdempotentRequest) = error("쓰지 않는다")
        override fun saveResponse(id: UUID, response: StoredResponse) = error("쓰지 않는다")
    }
}
