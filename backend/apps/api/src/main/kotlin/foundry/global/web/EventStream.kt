package foundry.global.web

import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import tools.jackson.databind.json.JsonMapper
import kotlin.time.Duration

/**
 * `text/event-stream` 응답. 헤더는 [open] 이 쓰므로 그 전의 거절은 보통의 오류 응답이 된다.
 * 버퍼에 남지 않게 사건마다 내보낸다.
 */
internal class EventStream(private val response: HttpServletResponse, private val json: JsonMapper) {
    fun open() {
        response.status = HttpStatus.OK.value()
        response.contentType = "text/event-stream;charset=UTF-8"
        // 화면 서버의 프록시가 압축하느라 모아 두지 않게 한다
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store, no-transform")
    }

    /** 끊긴 브라우저가 다시 연결할 때까지 기다릴 시간. */
    fun retry(after: Duration) = write("retry: ${after.inWholeMilliseconds}\n\n")

    /** JSON 은 줄바꿈을 `\n` 으로 적으므로 항상 한 줄이다. [id] 는 브라우저가 `Last-Event-ID` 로 돌려보낸다. */
    fun send(event: String, data: Any, id: String? = null) =
        write("event: $event\n${if (id == null) "" else "id: $id\n"}data: ${json.writeValueAsString(data)}\n\n")

    fun heartbeat() = write(":\n\n")

    private fun write(text: String) {
        response.outputStream.write(text.toByteArray())
        response.outputStream.flush()
    }
}
