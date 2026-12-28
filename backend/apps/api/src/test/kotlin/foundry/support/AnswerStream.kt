package foundry.support

import tools.jackson.databind.JsonNode
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.util.UUID

/** 스트림의 사건 이름과 data. 이름과 data 가 한 줄씩이 아니면 실패한다. 주석은 이름이 `:` 이고 data 가 없다. */
fun readEvents(body: String): List<Pair<String, JsonNode?>> {
    check(body.isEmpty() || body.endsWith("\n\n")) { "마지막 사건이 끝나지 않았다" }
    return body.removeSuffix("\n\n").split("\n\n").map { event ->
        val lines = event.split("\n")
        if (lines == listOf(":")) return@map ":" to null
        check(lines.size == 2 && lines[0].startsWith("event: ") && lines[1].startsWith("data: ")) { event }
        lines[0].removePrefix("event: ") to Contracts.json.readTree(lines[1].removePrefix("data: "))
    }
}

private val client: HttpClient = HttpClient.newHttpClient()

/** 답변을 사건마다 읽는다. [close] 하면 연결을 끊는다. */
class AnswerStream(private val response: HttpResponse<InputStream>) : AutoCloseable {
    private val body = response.body().bufferedReader()

    val status: Int get() = response.statusCode()

    fun header(name: String): String? = response.headers().firstValue(name).orElse(null)

    /** 다음 사건. heartbeat 는 건너뛴다. 스트림이 끝났으면 null. */
    fun next(): Pair<String, JsonNode>? {
        while (true) {
            val event = generateSequence { body.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            if (event.isEmpty()) return null
            val (name, data) = readEvents(event.joinToString("\n", postfix = "\n\n")).single()
            if (data != null) return name to data
        }
    }

    /** 끝까지 읽은 사건. */
    fun rest(): List<Pair<String, JsonNode>> = generateSequence { next() }.toList()

    override fun close() = body.close()
}

fun openAnswer(
    port: Int,
    session: TestSession,
    conversation: UUID,
    text: String = "질문",
    key: String = randomKey(),
): AnswerStream {
    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/conversations/$conversation/messages"))
        .headers(*session.headers, "Idempotency-Key", key, "Content-Type", "application/json")
        .POST(BodyPublishers.ofString(Contracts.json.writeValueAsString(mapOf("text" to text))))
    return AnswerStream(client.send(request.build(), BodyHandlers.ofInputStream()))
}
