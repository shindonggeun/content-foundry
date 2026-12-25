package foundry.spike.chatgptplan

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.net.URI

class Model(val slug: String, val displayName: String)

/** 추론 한 번의 결과. [COMPLETED] 만 정상 완료다. */
enum class Ending { COMPLETED, FAILED, INCOMPLETE, CUT_OFF, REJECTED, LOST }

class Answer(
    val ending: Ending,
    val status: Int? = null,
    val error: ErrorCode? = null,
    /** 오류 코드가 아닌 이유(응답 유실, 불완전 종료). */
    val reason: String? = null,
    val text: String = "",
    val searchedWeb: Boolean = false,
    val refused: Boolean = false,
    /** 모델이 낸 출력 항목. 함수 결과를 돌려줄 때 그대로 다시 보낸다. */
    val output: List<JsonNode> = emptyList(),
)

/** ChatGPT 플랜으로 부르는 API. 실패해도 다시 보내거나 다른 과금 방식으로 바꾸지 않는다. */
class PlanApi(private val endpoints: Endpoints, private val http: Http) {
    fun models(accessToken: String): List<Model> {
        val models = http.get(URI("${endpoints.api}/models"), accessToken).jsonOrThrow().get("models")
            ?: throw SpikeException("모델 목록 응답의 형식이 예상과 다릅니다.")
        return models.filter { it.text("visibility") == "list" }.mapNotNull { model ->
            val slug = model.text("slug")?.takeIf(MODEL_SLUG::matches) ?: return@mapNotNull null
            Model(slug, model.text("display_name").orEmpty().printable().replace(Regex("\\s+"), " ").take(60))
        }
    }

    fun respond(accessToken: String, request: ObjectNode): Answer {
        val stream = ResponseStream()
        val reader = SseReader(stream::accept)
        return try {
            val rejected = http.postStream(URI("${endpoints.api}/responses"), accessToken, json.writeValueAsBytes(request)) {
                reader.feed(it)
                stream.ending == null
            }?.rejected()
            if (rejected != null) Answer(Ending.REJECTED, rejected.status, rejected.error) else stream.answer()
        } catch (e: LostResponse) {
            Answer(Ending.LOST, reason = e.reason)
        }
    }

    companion object {
        val MODEL_SLUG = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")
    }
}

/** `response.*` 이벤트를 모아 결과를 정한다. */
private class ResponseStream {
    var ending: Ending? = null
        private set
    private val text = StringBuilder()
    private var output = mutableListOf<JsonNode>()
    private var refused = false
    private var error: ErrorCode? = null
    private var reason: String? = null

    fun accept(data: String) {
        if (ending != null) return
        val event = parseJson(data.toByteArray()) ?: return
        val type = event.text("type") ?: return
        val response = event.get("response")
        when (type) {
            "response.output_text.delta" -> text.append(event.text("delta").orEmpty())
            "response.refusal.delta" -> refused = true
            "response.output_item.done" -> event.get("item")?.let(output::add)
            "response.completed" -> {
                // 완료 이벤트에 전체 출력이 있으면 그것을 쓴다
                response?.get("output")?.toList()?.takeIf { it.isNotEmpty() }?.let { output = it.toMutableList() }
                ending = Ending.COMPLETED
            }
            "response.failed" -> fail(ErrorCode.of(response))
            "error" -> fail(ErrorCode.of(event))
            "response.incomplete" -> {
                ending = Ending.INCOMPLETE
                reason = ErrorCode(response?.get("incomplete_details")?.text("reason"), null).code
            }
        }
    }

    fun answer(): Answer {
        val searchedWeb = output.any { it.text("type") == "web_search_call" && it.text("status") == "completed" }
        return Answer(ending ?: Ending.CUT_OFF, 200, error, reason, text.toString(), searchedWeb, refused, output)
    }

    private fun fail(code: ErrorCode) {
        ending = Ending.FAILED
        error = code
    }
}

/** SSE 의 data 만 이벤트 단위로 넘긴다. 줄이 끝난 뒤에 디코딩하므로 한글이 조각 경계에서 깨지지 않는다. */
class SseReader(private val onData: (String) -> Unit) {
    private val line = ByteArrayOutputStream()
    private val data = mutableListOf<String>()

    fun feed(bytes: ByteArray) = bytes.forEach { byte ->
        if (byte == '\n'.code.toByte()) endLine() else line.write(byte.toInt())
    }

    private fun endLine() {
        val text = line.toString(Charsets.UTF_8).removeSuffix("\r")
        line.reset()
        if (text.startsWith("data:")) {
            data += text.removePrefix("data:").removePrefix(" ")
        } else if (text.isEmpty() && data.isNotEmpty()) {
            onData(data.joinToString("\n"))
            data.clear()
        }
    }
}
