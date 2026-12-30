package foundry.domainlayer.text.adapter.out.chatgpt

import foundry.domainlayer.connection.adapter.out.chatgpt.Endpoints
import foundry.domainlayer.connection.adapter.out.chatgpt.Http
import foundry.domainlayer.connection.adapter.out.chatgpt.NotSentException
import foundry.domainlayer.connection.adapter.out.chatgpt.StreamSignal
import foundry.domainlayer.connection.adapter.out.chatgpt.errorCode
import foundry.domainlayer.connection.adapter.out.chatgpt.json
import foundry.domainlayer.connection.adapter.out.chatgpt.parseJson
import foundry.domainlayer.connection.adapter.out.chatgpt.safeErrorCode
import foundry.domainlayer.connection.adapter.out.chatgpt.text
import foundry.domainlayer.connection.application.service.AccessRefusal
import foundry.domainlayer.connection.application.service.AccessRefusedException
import foundry.domainlayer.connection.application.service.ChatGptAccess
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.application.port.out.TextStream
import foundry.domainlayer.text.domain.model.Citation
import foundry.domainlayer.text.domain.model.LimitKind
import foundry.domainlayer.text.domain.model.TextCarry
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextLimit
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.TextRole
import foundry.domainlayer.text.domain.model.ToolCall
import foundry.domainlayer.text.domain.model.ToolSpec
import foundry.domainlayer.text.domain.model.ToolTurn
import foundry.global.error.kinds
import foundry.global.transaction.requireNoTransaction
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS

/**
 * 연결한 사용자의 ChatGPT 구독으로 Responses API 를 부른다. 저장하지 않게 하므로(`store: false`) 결과를 나중에 조회할 수 없다.
 * 토큰, 대화 글, 공급사의 오류 문장은 로그와 예외에 적지 않는다.
 *
 * 요청과 사건의 모양은 #33 의 시험 도구를 따랐고 실제 응답으로 확인하지 않았다(ADR-045).
 */
internal class ChatGptText(
    endpoints: Endpoints,
    private val access: ChatGptAccess,
    override val model: String,
    /** 거절한 응답의 본문을 기다리는 시간. */
    private val errorBodyWait: Duration = Duration.ofSeconds(10),
    private val reasoning: Map<String, String> = emptyMap(),
) : TextPort, AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val http = Http(connectTimeout = Duration.ofSeconds(10))
    private val uri = URI("${endpoints.api}/responses")

    /** 토큰을 얻고 요청을 보내기까지만 도는 스레드. */
    private val sending: MutableSet<Thread> = ConcurrentHashMap.newKeySet()

    override val provider = TextProvider.CHATGPT

    /**
     * 토큰 갱신은 1분까지 걸릴 수 있어 따로 띄운 스레드에서 한다. 요청 스레드는 그동안 heartbeat 를 보낸다.
     * 실행기에 넣지 않는다. 종료하면서 스레드를 interrupt 하면 갱신 중이던 refresh token 을 잃는다.
     */
    override fun start(request: TextRequest): TextStream {
        // 토큰은 다른 스레드가 얻으므로 ChatGptAccess 의 검사가 부른 쪽의 트랜잭션을 보지 못한다
        requireNoTransaction()
        val stream = ResponseStream(request.webSearchLimit > 0)
        val thread = Thread.ofVirtual().name("chatgpt-text").unstarted {
            try {
                stream.send(request)
            } finally {
                sending -= Thread.currentThread()
            }
        }
        sending += thread
        thread.start()
        return stream
    }

    /** 갱신한 토큰을 저장할 때까지 기다린다. DB 와 토큰 파일을 쓰는 빈보다 먼저 닫힌다. */
    override fun close() {
        val deadline = System.nanoTime() + SEND_WAIT.toNanos()
        // 0 은 끝없이 기다리라는 뜻이다
        sending.forEach { it.join(Duration.ofNanos(deadline - System.nanoTime()).toMillis().coerceAtLeast(1)) }
    }

    private fun requestBody(request: TextRequest): ByteArray = json.writeValueAsBytes(
        buildMap {
            put("model", model)
            put("store", false)
            put("stream", true)
            put("instructions", request.instructions)
            if (reasoning.isNotEmpty()) put("reasoning", reasoning)
            val messages = request.messages.map {
                val (role, type) = when (it.role) {
                    TextRole.USER -> "user" to "input_text"
                    TextRole.ASSISTANT -> "assistant" to "output_text"
                }
                mapOf("role" to role, "content" to listOf(mapOf("type" to type, "text" to it.text)))
            }
            put("input", messages + request.turns.flatMap(::turnItems))
            // 마지막 왕복은 앞의 도구 호출과 결과만 있고 도구가 없다. 이어질 요청이 없으니 추론도 받지 않는다
            if (request.tools.isNotEmpty()) {
                val functions = toolsJson(request.tools)
                if (request.webSearchLimit > 0) {
                    put("tools", functions + mapOf("type" to "web_search"))
                    put("max_tool_calls", request.webSearchLimit)
                } else {
                    put("tools", functions)
                }
                put("parallel_tool_calls", false)
                // 서버에 대화가 남지 않으므로 추론을 암호문으로 받아 다음 요청에 돌려준다
                put("include", listOf("reasoning.encrypted_content"))
            }
        },
    )

    /** 이 연결은 함수를 namespace 로 묶어야 한다고 보고 시험 도구와 같은 모양을 쓴다. 확인되면 여기만 고친다(#33). */
    private fun toolsJson(specs: List<ToolSpec>) = listOf(
        mapOf(
            "type" to "namespace", "name" to "research", "description" to "조사에 쓰는 도구",
            "tools" to specs.map { spec ->
                val parameters = mapOf(
                    "type" to "object",
                    "additionalProperties" to false,
                    "required" to spec.parameters.keys,
                    "properties" to spec.parameters.mapValues { mapOf("type" to "string", "description" to it.value) },
                )
                mapOf(
                    "type" to "function", "name" to spec.name, "description" to spec.description,
                    "strict" to true, "parameters" to parameters,
                )
            },
        ),
    )

    /** 모델이 낸 항목은 추론까지 받은 그대로 돌려준다. */
    private fun turnItems(turn: ToolTurn): List<Any> = (turn.carry as? Output)?.items.orEmpty() + turn.results.map {
        mapOf("type" to "function_call_output", "call_id" to it.callId, "output" to json.writeValueAsString(it.output))
    }

    private class Output(val items: List<JsonNode>) : TextCarry

    /** HTTP 스레드는 [signals] 에 넣기만 하고, [next] 를 부르는 스레드가 해석한다. */
    private inner class ResponseStream(private val hosted: Boolean) : TextStream {
        private val signals = LinkedBlockingQueue<StreamSignal>()
        private val lock = Any()
        private var closed = false
        private var call: CompletableFuture<*>? = null

        /** 요청을 보내지 못한 이유. [signals] 에 끝을 넣기 전에 적는다. */
        private var notSent: TextFailure? = null

        // 여기부터는 next 를 부르는 스레드만 쓴다
        private val events = SseReader(::read)
        private val ready = ArrayDeque<TextEvent>()
        private val errorBody = ByteArrayOutputStream()
        private val items = mutableListOf<JsonNode>()
        private var head: StreamSignal.Head? = null
        private var ended = false
        private val citations = linkedMapOf<String, Citation>()

        /** 어떤 예외에도 끝을 넣는다. 빠지면 보내지 않은 것이 확실한데도 결과를 모르는 답변이 된다. */
        fun send(request: TextRequest) {
            try {
                val token = access.accessToken(request.requestedBy, request.purpose)
                val body = requestBody(request)
                // close 와 같은 잠금이라, 닫힌 뒤에 아무도 읽지 않는 요청이 나가지 않는다
                synchronized(lock) { if (!closed) call = http.postStream(uri, token, body, signals::put) }
            } catch (e: Throwable) {
                if (e !is AccessRefusedException) log.warn("ChatGPT 에 요청을 보내지 못했습니다 cause={}", e.kinds())
                notSent = if (e is AccessRefusedException) failureOf(e.refusal) else TextFailure.TOKEN_UNAVAILABLE
                signals.put(StreamSignal.End(failure = null))
            }
        }

        override fun next(wait: Duration): TextEvent? {
            val deadline = System.nanoTime() + wait.toNanos()
            while (!ended) {
                val event = ready.removeFirstOrNull()
                if (event != null) {
                    ended = event !is TextEvent.Delta && event !is TextEvent.Progress && event !is TextEvent.WebSearch
                    return event
                }
                accept(signals.poll(deadline - System.nanoTime(), NANOSECONDS) ?: return null)
            }
            return null
        }

        override fun close(): Unit = synchronized(lock) {
            closed = true
            call?.cancel(true)
        }

        private fun accept(signal: StreamSignal) {
            val rejected = head?.status?.let { it != 200 } == true
            when (signal) {
                is StreamSignal.Head -> {
                    head = signal
                    // 거절이라는 답은 이미 받았다. 본문이 늦으면 코드 없이 끝낸다
                    if (signal.status != 200) {
                        CompletableFuture.delayedExecutor(errorBodyWait.toMillis(), MILLISECONDS).execute(::close)
                    }
                }
                is StreamSignal.Chunk -> if (rejected) errorBody.write(signal.bytes) else events.feed(signal.bytes)
                is StreamSignal.TooLarge -> ready += if (rejected) rejection() else TextEvent.Failed(TextFailure.TOO_LONG)
                is StreamSignal.End -> ready += when {
                    notSent != null -> TextEvent.Failed(checkNotNull(notSent))
                    rejected -> rejection()
                    signal.failure is NotSentException -> {
                        log.warn("ChatGPT 에 연결하지 못했습니다({})", signal.failure.reason)
                        TextEvent.Failed(TextFailure.PROVIDER_ERROR)
                    }
                    else -> TextEvent.Lost
                }
            }
        }

        private fun rejection(): TextEvent.Failed =
            failed(checkNotNull(head).status, parseJson(errorBody.toByteArray()))

        private fun read(data: String) {
            val event = parseJson(data.toByteArray()) ?: return
            when (event.text("type")) {
                "response.output_text.delta" -> event.text("delta")?.let { ready += TextEvent.Delta(it) }
                "response.refusal.delta", "response.refusal.done" -> ready += TextEvent.Failed(TextFailure.REFUSED)
                "response.output_text.annotation.added" -> {
                    if (hosted) event.get("annotation")?.let(::cite)
                    ready += TextEvent.Progress
                }
                "response.output_item.done" -> {
                    event.get("item")?.let(items::add)
                    ready += TextEvent.Progress
                }
                "response.completed" -> ready += completed(event.get("response")?.get("output"))
                "response.incomplete" -> ready += TextEvent.Failed(TextFailure.INCOMPLETE)
                "response.failed" -> ready += failed(status = null, event.get("response"))
                "error" -> ready += failed(status = null, event)
                else -> ready += TextEvent.Progress
            }
        }

        /** 완료 사건에 전체 출력이 있으면 그것을 쓴다. */
        private fun completed(full: JsonNode?): TextEvent {
            val output = full?.takeIf { it.isArray && (hosted || !it.isEmpty) }?.values()?.toList() ?: items
            if (hosted) {
                val searches = output.filter { it.text("type") == "web_search_call" }
                val rejected = searches.any { it.text("status") == "failed" }
                // 인용과 호출을 개별 연결할 수 없어 일부라도 미완료라면 새 읽기 권한을 주지 않는다.
                if (!rejected && searches.any { it.text("status") != "completed" }) {
                    return TextEvent.Failed(TextFailure.INCOMPLETE)
                }
                val messages = output.filter { it.text("type") == "message" }
                // 스트리밍 중 보였지만 확정 출력에서 빠진 출처는 버린다.
                if (full != null || messages.isNotEmpty()) citations.clear()
                messages.filter { it.text("status") in setOf(null, "completed") }.forEach { message ->
                    message.get("content")?.values()?.filter { it.text("type") == "output_text" }?.forEach { part ->
                        part.get("annotations")?.values()?.forEach(::cite)
                    }
                }
                // 한 답의 인용은 개별 호출과 일대일로 연결되지 않는다. 호출 정보 없이 인용만 와도 한 번을 쓴다.
                if (searches.isNotEmpty() || citations.isNotEmpty()) {
                    ready += TextEvent.WebSearch(searches.size.coerceAtLeast(1), citations.values.toList(), rejected)
                }
                if (rejected) return TextEvent.Failed(TextFailure.REJECTED)
            }
            val calls = output.filter { it.text("type") == "function_call" }
            return if (calls.isEmpty()) TextEvent.Completed else TextEvent.ToolCalls(calls.map(::toolCall), Output(output))
        }

        private fun cite(annotation: JsonNode) {
            if (annotation.text("type") != "url_citation") return
            val url = annotation.text("url") ?: return
            citations[url] = Citation(url, annotation.text("title").orEmpty())
        }

        /** 읽지 못한 인자는 비워 둔다. 도구가 틀린 인자로 거절한다. */
        private fun toolCall(item: JsonNode): ToolCall {
            val arguments = item.text("arguments")?.let { parseJson(it.toByteArray()) }?.properties().orEmpty()
                .filter { (_, value) -> value.isString }.associate { (name, value) -> name to value.stringValue() }
            return ToolCall(item.text("call_id").orEmpty(), item.text("name").orEmpty(), arguments)
        }

        /** [status] 가 null 이면 이미 시작한 스트림 안에서 온 오류다. */
        private fun failed(status: Int?, envelope: JsonNode?): TextEvent.Failed {
            val code = envelope?.errorCode() ?: safeErrorCode(envelope?.text("code"))
            val error = envelope?.get("error") ?: envelope?.get("detail") ?: envelope
            val param = error?.text("param") ?: envelope?.text("param")
            val rejectedReasoning = reasoning.isNotEmpty() && (status == null || status in 400..499) &&
                (param == "reasoning" || param?.startsWith("reasoning.") == true)
            // 일부 스트림 오류는 필드 이름 없이 요청을 거절한 코드만 돌려준다
            val rejectedRequest = reasoning.isNotEmpty() && status == null && param == null &&
                (code in REQUEST_REJECTION_CODES || error?.text("type") == "invalid_request_error")
            val rejectedSearch = hosted && !rejectedReasoning && (status == null || status in 400..499) &&
                (param == "tools" || param?.startsWith("tools[1]") == true || param == "tools.1" || param?.startsWith("tools.1.") == true ||
                    param == "max_tool_calls" || code?.contains("web_search") == true || (status == 403 && param == null))
            val failure = when {
                status == 429 || code in LIMIT_CODES -> {
                    val kind = if (code == RATE_LIMIT_CODE) LimitKind.RATE_LIMIT else LimitKind.USAGE_LIMIT
                    // 초 단위만 읽는다. 날짜로 오면 기본 기간을 쓴다
                    val retryAfter = head?.retryAfter?.toLongOrNull()?.takeIf { it >= 0 }?.let(Duration::ofSeconds)
                    TextEvent.Failed(TextFailure.LIMIT_REACHED, TextLimit(kind, retryAfter))
                }
                code?.endsWith("user_not_eligible") == true -> TextEvent.Failed(TextFailure.NOT_ELIGIBLE)
                // 연결 상태는 바꾸지 않는다. 토큰이 정말 끊겼는지는 다음 갱신이 확인한다
                status == 401 -> TextEvent.Failed(TextFailure.RELOGIN_REQUIRED)
                rejectedSearch || rejectedReasoning || rejectedRequest || status in 400..499 -> TextEvent.Failed(TextFailure.REJECTED)
                else -> TextEvent.Failed(TextFailure.PROVIDER_ERROR)
            }
            if (rejectedSearch && failure.reason in setOf(TextFailure.REJECTED, TextFailure.NOT_ELIGIBLE)) {
                ready += TextEvent.WebSearch(1, emptyList(), rejected = true)
            }
            val message = when {
                failure.reason != TextFailure.REJECTED -> "ChatGPT 가 오류로 답했습니다."
                rejectedReasoning -> "ChatGPT 가 추론 설정을 거절했습니다."
                else -> "ChatGPT 가 요청을 거절했습니다."
            }
            log.warn("{} HTTP {} 사유 {}", message, status ?: 200, failure.reason)
            return failure
        }
    }

    private companion object {
        /** 종료할 때 갱신 중인 토큰을 기다리는 시간. 갱신 요청 하나의 제한 30초보다 길다. */
        val SEND_WAIT: Duration = Duration.ofSeconds(35)
        const val RATE_LIMIT_CODE = "rate_limit_exceeded"
        val LIMIT_CODES = setOf(RATE_LIMIT_CODE, "subscription_sharing_usage_limit_exceeded")
        val REQUEST_REJECTION_CODES = setOf(
            "invalid_request_error", "invalid_parameter", "invalid_value", "unsupported_parameter", "unsupported_value",
        )

        fun failureOf(refusal: AccessRefusal) = when (refusal) {
            AccessRefusal.NOT_CONNECTED -> TextFailure.NOT_CONNECTED
            AccessRefusal.RELOGIN_REQUIRED -> TextFailure.RELOGIN_REQUIRED
            AccessRefusal.NOT_OWNER -> TextFailure.NOT_OWNER
            AccessRefusal.OWNER_INACTIVE -> TextFailure.OWNER_INACTIVE
            AccessRefusal.CONSENT_REQUIRED -> TextFailure.CONSENT_REQUIRED
            AccessRefusal.TRY_LATER -> TextFailure.TOKEN_UNAVAILABLE
        }
    }
}

/** SSE 의 data 만 사건 단위로 넘긴다. 줄이 끝난 뒤에 디코딩하므로 한글이 조각 경계에서 깨지지 않는다. */
private class SseReader(private val onData: (String) -> Unit) {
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
