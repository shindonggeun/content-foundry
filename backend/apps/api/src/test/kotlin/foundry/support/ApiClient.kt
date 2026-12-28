package foundry.support

import org.junit.jupiter.api.Assertions.assertEquals
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors

private val client: HttpClient = HttpClient.newHttpClient()

/** [body] 가 있으면 [contentType] 을 붙여 보낸다. */
fun request(
    port: Int,
    method: String,
    path: String,
    vararg headers: String,
    body: String? = null,
    contentType: String = "application/json",
): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
    if (headers.isNotEmpty()) request.headers(*headers)
    if (body != null) request.header("Content-Type", contentType)
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
}

/**
 * [head] 만 그대로 보내고 오류 응답을 본문의 첫 `}` 까지 읽는다. HttpClient 가 막는 잘못된 URI 나, 본문이 도착하기
 * 전의 응답을 볼 때 쓴다. 서버가 답하기 전에 본문을 기다리면 10초 뒤 실패한다.
 */
fun sendHead(port: Int, vararg head: String): String = Socket("127.0.0.1", port).use { socket ->
    socket.soTimeout = 10_000
    val lines = head.toList() + listOf("Host: 127.0.0.1", "Connection: close", "", "")
    socket.getOutputStream().write(lines.joinToString("\r\n").toByteArray())
    // Tomcat 은 답한 뒤에도 남은 본문을 버리느라 연결을 바로 닫지 않는다. 닫힐 때까지 읽으면 안 된다
    val reader = socket.getInputStream().bufferedReader()
    buildString {
        while (!endsWith('}')) append(reader.read().takeIf { it >= 0 }?.toChar() ?: break)
    }
}

/** 로그인 ID 와 비밀번호는 매번 임의 값이다. */
class TestUser(val id: UUID, val loginId: String, val password: String) {
    fun login(port: Int, password: String = this.password, vararg headers: String): HttpResponse<String> = request(
        port, "POST", "/api/v1/auth/login", *headers,
        body = Contracts.json.writeValueAsString(mapOf("loginId" to loginId, "password" to password)),
    )

    /** 실제 로그인 경로로 세션을 얻는다. */
    fun openSession(port: Int, vararg headers: String): TestSession {
        val response = login(port, headers = headers)
        assertEquals(200, response.statusCode(), response.body())
        val cookie = response.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')
        return TestSession(cookie, Contracts.json.readTree(response.body())["csrfToken"].asString())
    }

    companion object {
        fun random() = TestUser(UUID.randomUUID(), "user-${UUID.randomUUID()}", UUID.randomUUID().toString())
    }
}

/** [cookie] 는 `이름=값` 이다. */
class TestSession(val cookie: String, val csrfToken: String) {
    val headers: Array<String> get() = arrayOf("Cookie", cookie, "X-CSRF-Token", csrfToken)
}

fun randomKey(): String = "key-${UUID.randomUUID()}"

fun randomSlug(): String = "c-${UUID.randomUUID()}"

fun createChannel(
    port: Int,
    session: TestSession,
    key: String = randomKey(),
    slug: String = randomSlug(),
    locale: String = "ko-KR",
    zoneId: String = "Asia/Seoul",
): HttpResponse<String> = request(
    port, "POST", "/api/v1/channels", *session.headers, "Idempotency-Key", key,
    body = Contracts.json.writeValueAsString(mapOf("slug" to slug, "locale" to locale, "zoneId" to zoneId)),
)

/** 만든 채널의 ID. */
fun newChannel(port: Int, session: TestSession): UUID {
    val response = createChannel(port, session)
    assertEquals(201, response.statusCode(), response.body())
    return UUID.fromString(Contracts.json.readTree(response.body())["channelId"].asString())
}

fun startDiscovery(port: Int, session: TestSession, channel: Any, key: String = randomKey()): HttpResponse<String> =
    request(port, "POST", "/api/v1/channels/$channel/discovery-runs", *session.headers, "Idempotency-Key", key)

fun createTopic(
    port: Int,
    session: TestSession,
    channel: Any,
    key: String = randomKey(),
    title: String = "인터넷은 어떻게 바다를 건너갈까?",
    brief: String? = null,
): HttpResponse<String> = request(
    port, "POST", "/api/v1/channels/$channel/topics", *session.headers, "Idempotency-Key", key,
    body = Contracts.json.writeValueAsString(mapOf("title" to title, "brief" to brief)),
)

/** 만든 주제의 ID. */
fun newTopic(port: Int, session: TestSession, channel: UUID): UUID {
    val response = createTopic(port, session, channel)
    assertEquals(201, response.statusCode(), response.body())
    return UUID.fromString(Contracts.json.readTree(response.body())["topicId"].asString())
}

fun createContent(port: Int, session: TestSession, topic: Any, key: String = randomKey()): HttpResponse<String> =
    request(port, "POST", "/api/v1/topics/$topic/contents", *session.headers, "Idempotency-Key", key)

/** 만든 콘텐츠의 ID. */
fun newContent(port: Int, session: TestSession, topic: UUID): UUID {
    val response = createContent(port, session, topic)
    assertEquals(201, response.statusCode(), response.body())
    return UUID.fromString(Contracts.json.readTree(response.body())["contentId"].asString())
}

fun createConversation(
    port: Int,
    session: TestSession,
    channel: Any,
    key: String = randomKey(),
    contentId: Any? = null,
    title: String? = null,
): HttpResponse<String> = request(
    port, "POST", "/api/v1/channels/$channel/conversations", *session.headers, "Idempotency-Key", key,
    body = Contracts.json.writeValueAsString(mapOf("contentId" to contentId?.toString(), "title" to title)),
)

/** 만든 대화의 ID. */
fun newConversation(port: Int, session: TestSession, channel: UUID): UUID {
    val response = createConversation(port, session, channel)
    assertEquals(201, response.statusCode(), response.body())
    return UUID.fromString(Contracts.json.readTree(response.body())["conversationId"].asString())
}

/** 답변 스트림이 끝날 때까지 기다린다. */
fun sendMessage(
    port: Int,
    session: TestSession,
    conversation: Any,
    key: String = randomKey(),
    text: String = "질문",
): HttpResponse<String> = request(
    port, "POST", "/api/v1/conversations/$conversation/messages", *session.headers, "Idempotency-Key", key,
    body = Contracts.json.writeValueAsString(mapOf("text" to text)),
)

fun stopAnswer(port: Int, session: TestSession, conversation: Any, message: Any): HttpResponse<String> =
    request(port, "PUT", "/api/v1/conversations/$conversation/messages/$message/stop", *session.headers)

/** [action] 을 스레드 [count] 개에서 동시에 시작하고 번호 순서대로 결과를 돌려준다. */
fun <T> concurrently(count: Int, action: (Int) -> T): List<T> {
    val barrier = CyclicBarrier(count)
    return Executors.newFixedThreadPool(count).use { pool ->
        pool.invokeAll(List(count) { index -> Callable { barrier.await(); action(index) } }).map { it.get() }
    }
}

/** 상태와 코드, 틀린 항목의 위치, `Error` 스키마를 함께 확인한다. */
fun assertError(status: Int, code: String, response: HttpResponse<String>, vararg paths: String) {
    assertEquals(status, response.statusCode(), response.body())
    val body = Contracts.json.readTree(response.body())
    assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("Error"), body))
    assertEquals(code, body["code"].asString())
    assertEquals(paths.toSet(), body["details"].values().map { it["path"].asString() }.toSet())
}

/** `traceId` 를 뺀 오류 본문. */
fun errorWithoutTraceId(response: HttpResponse<String>): Map<String, Any> =
    Contracts.json.readTree(response.body()).properties().filter { it.key != "traceId" }.associate { it.key to it.value }
