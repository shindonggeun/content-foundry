package foundry.domainlayer.conversation.adapter.`in`.web

import foundry.domainlayer.conversation.application.service.AnswerClient
import foundry.domainlayer.conversation.domain.model.Message
import foundry.domainlayer.conversation.domain.model.Turn
import foundry.domainlayer.text.domain.model.ToolNotice
import foundry.domainlayer.text.domain.model.ToolState
import foundry.global.web.EventStream
import jakarta.servlet.http.HttpServletResponse
import tools.jackson.databind.json.JsonMapper

class AcceptedEvent(val userMessage: MessageResponse, val answer: MessageResponse)

class DeltaEvent(val text: String)

class ToolEvent(val tool: String, val state: ToolState, val target: String, val reason: String?, val count: Int?)

class FinishedEvent(val message: MessageResponse)

/** 답변을 [EventStream] 으로 쓴다. */
internal class AnswerEvents(response: HttpServletResponse, json: JsonMapper) : AnswerClient {
    private val stream = EventStream(response, json)

    override fun accepted(turn: Turn) {
        stream.open()
        stream.send("accepted", AcceptedEvent(turn.question.toResponse(), turn.answer.toResponse()))
    }

    override fun delta(text: String) = stream.send("delta", DeltaEvent(text))

    override fun tool(notice: ToolNotice) =
        stream.send("tool", notice.run { ToolEvent(tool, state, target, reason, count) })

    override fun finished(answer: Message) = stream.send("finished", FinishedEvent(answer.toResponse()))

    override fun heartbeat() = stream.heartbeat()
}
