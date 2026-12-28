package foundry.api.conversation

import foundry.application.conversation.AnswerClient
import foundry.application.conversation.Message
import foundry.application.conversation.Turn
import foundry.application.text.ToolNotice
import foundry.application.text.ToolState
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import tools.jackson.databind.json.JsonMapper

class AcceptedEvent(val userMessage: MessageResponse, val answer: MessageResponse)

class DeltaEvent(val text: String)

class ToolEvent(val tool: String, val state: ToolState, val target: String, val reason: String?, val count: Int?)

class FinishedEvent(val message: MessageResponse)

/**
 * 답변을 `text/event-stream` 으로 쓴다. 헤더는 첫 사건과 함께 쓰므로 그 전의 거절은 보통의 오류 응답이 된다.
 * 버퍼에 남지 않게 사건마다 내보낸다.
 */
internal class AnswerEvents(private val response: HttpServletResponse, private val json: JsonMapper) : AnswerClient {
    override fun accepted(turn: Turn) {
        response.status = HttpStatus.OK.value()
        response.contentType = "text/event-stream;charset=UTF-8"
        // 화면 서버의 프록시가 압축하느라 모아 두지 않게 한다
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store, no-transform")
        send("accepted", AcceptedEvent(turn.question.toResponse(), turn.answer.toResponse()))
    }

    override fun delta(text: String) = send("delta", DeltaEvent(text))

    override fun tool(notice: ToolNotice) =
        send("tool", notice.run { ToolEvent(tool, state, target, reason, count) })

    override fun finished(answer: Message) = send("finished", FinishedEvent(answer.toResponse()))

    override fun heartbeat() = write(":\n\n")

    /** JSON 은 줄바꿈을 `\n` 으로 적으므로 항상 한 줄이다. */
    private fun send(event: String, data: Any) = write("event: $event\ndata: ${json.writeValueAsString(data)}\n\n")

    private fun write(text: String) {
        response.outputStream.write(text.toByteArray())
        response.outputStream.flush()
    }
}
