package foundry.domainlayer.conversation.adapter.`in`.web

import foundry.domainlayer.conversation.domain.model.Answer
import foundry.domainlayer.conversation.domain.model.AnswerReason
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Message
import foundry.domainlayer.conversation.domain.model.Turn
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRole
import foundry.domainlayer.text.domain.model.ToolNotice
import foundry.domainlayer.text.domain.model.ToolState
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.readEvents
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/** 답변 스트림의 모양. 서버가 쓰는 JsonMapper 를 그대로 쓴다. */
@ApiServerTest
class AnswerEventsTest @Autowired constructor(private val json: JsonMapper) {
    private val response = MockHttpServletResponse()
    private val events = AnswerEvents(response, json)

    @Test
    fun `events are one line of json and follow the contract`() {
        val question = Message(UUID.randomUUID(), 1, TextRole.USER, "첫 줄\n둘째 줄", Instant.now(), answer = null)
        assertFalse(response.isCommitted)
        events.accepted(Turn(question, answer(AnswerState.STREAMING, "")))
        assertTrue(response.isCommitted, "기다리지 않고 바로 내보낸다")
        events.delta("줄\n바꿈 \uD83C\uDFAC")
        events.heartbeat()
        events.tool(ToolNotice("search_web", ToolState.DONE, "해저\n케이블", count = 0))
        events.tool(ToolNotice("read_page", ToolState.FAILED, "https://a.example.test/", "URL_NOT_ALLOWED"))
        events.finished(answer(AnswerState.INTERRUPTED, "줄\n바꿈", AnswerReason.RESPONSE_LOST))

        assertEquals(200, response.status)
        assertEquals("text/event-stream;charset=UTF-8", response.contentType)
        assertEquals("private, no-store, no-transform", response.getHeader("Cache-Control"))
        val seen = readEvents(response.contentAsString)
        assertEquals(listOf("accepted", "delta", ":", "tool", "tool", "finished"), seen.map { it.first })
        assertEquals("줄\n바꿈 \uD83C\uDFAC", seen[1].second!!["text"].asString())
        mapOf(
            0 to "AnswerAcceptedEvent", 1 to "AnswerDeltaEvent", 3 to "AnswerToolEvent", 4 to "AnswerToolEvent",
            5 to "AnswerFinishedEvent",
        ).forEach { (index, schema) ->
            val data = checkNotNull(seen[index].second)
            assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), data), schema)
        }
    }

    private fun answer(state: AnswerState, text: String, reason: AnswerReason? = null): Message {
        val finishedAt = Instant.now().takeIf { state != AnswerState.STREAMING }
        val answer = Answer(state, reason, TextProvider.FAKE, "fake-text-1", 3, stopRequested = false, finishedAt)
        return Message(UUID.randomUUID(), 2, TextRole.ASSISTANT, text, Instant.now(), answer)
    }
}
