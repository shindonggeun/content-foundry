package foundry

import foundry.api.InvalidRequestException
import foundry.api.conversation.readImport
import foundry.application.auth.PasswordHasher
import foundry.application.channel.ChannelRole
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.MemoryConversationStore
import foundry.support.TestSession
import foundry.support.assertError
import foundry.support.channelAccess
import foundry.support.randomKey
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.time.Duration
import java.util.UUID

/** P2-13, P2-14: 형식과 권한을 보는 순서. 대화는 메모리에 있다. 멱등 기록은 테이블이 없어서, 저장까지 가면 500 이다. */
@ApiServerTest
@Import(ManualAnswerRequestTest.Stores::class)
@ExtendWith(OutputCaptureExtension::class)
class ManualAnswerRequestTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
    private val conversations: MemoryConversationStore,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class Stores {
        @Bean
        @Primary
        fun memoryConversations() = MemoryConversationStore()

        @Bean
        @Primary
        fun editorEverywhere() = channelAccess(ChannelRole.EDITOR)
    }

    private lateinit var session: TestSession
    private lateinit var path: String
    private val valid = """{"importedFrom":"GEMINI","question":"질문","answer":"답"}"""

    @BeforeEach
    fun login() {
        val user = store.addUser(passwords)
        session = user.openSession(port)
        path = pathOf(conversations.add(user.id).id)
    }

    /** 서버와 계약이 같은 필드를 거절한다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{} | /importedFrom,/question,/answer""",
            """{"importedFrom":"CLAUDE","question":" ","answer":" \n"} | /importedFrom,/question,/answer""",
            """{"importedFrom":null,"question":null,"answer":null,"format":null} | /importedFrom,/question,/answer""",
            """{"importedFrom":1,"question":["a"],"answer":{"a":1},"format":1} | /importedFrom,/question,/answer,/format""",
            """{"importedFrom":"OTHER","question":"질문","answer":"답","format":"XML","provider":"CHATGPT"} | /format,/provider""",
        ],
    )
    fun `wrong fields are named as in the contract`(body: String, paths: String) {
        val expected = paths.split(",").toSet()
        val violations = Contracts.violations(Contracts.openApiSchema("AnswerImport"), Contracts.json.readTree(body))
        assertEquals(expected, violations.map { "/" + it.split("/")[1] }.toSet())
        assertError(400, "VALIDATION_FAILED", import(body), *expected.toTypedArray())
    }

    /** 계약의 schema 로 적을 수 없는 규칙이다. 답변의 길이는 줄바꿈을 맞춘 뒤에 잰다. */
    @Test
    fun `text rules name the line`() {
        val long = Contracts.json.writeValueAsString(
            mapOf("importedFrom" to "OTHER", "question" to "가".repeat(10_001), "answer" to "가".repeat(100_001)),
        )
        assertError(400, "VALIDATION_FAILED", import(long), "/question", "/answer")
        val control = import("""{"importedFrom":"OTHER","question":"질문","answer":"비밀\r\n둘째\u0000"}""")
        assertError(400, "VALIDATION_FAILED", control, "/answer")
        assertTrue("2번째 줄에 받지 않는 글자 U+0000" in control.body() && "비밀" !in control.body(), control.body())
    }

    @Test
    fun `body may be one mebibyte`() {
        val limit = 1_048_576
        val exact = valid + " ".repeat(limit - valid.toByteArray().size)
        assertError(500, "INTERNAL_ERROR", import(exact))
        assertError(400, "VALIDATION_FAILED", import("$exact "), "")
    }

    @Test
    fun `ids, key, csrf token and export format are checked`() {
        val export = path.replace("imports", "prompt-export")
        listOf(path to "POST", export to "GET").forEach { (target, method) ->
            assertError(401, "AUTHENTICATION_REQUIRED", request(port, method, target))
            val badId = target.replace(Regex("[0-9a-f-]{36}"), "1-1-1-1-1")
            val headers = session.headers + arrayOf("Idempotency-Key", randomKey())
            assertError(400, "VALIDATION_FAILED", request(port, method, badId, *headers, body = valid), "conversationId")
        }
        assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *session.headers, body = valid), "Idempotency-Key")
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "POST", path, "Cookie", session.cookie, body = valid))
        listOf("XML", "json", "").forEach {
            val response = request(port, "GET", "$export?format=$it", *session.headers)
            assertError(400, "VALIDATION_FAILED", response, "format")
        }
        listOf("", "?format=JSON").forEach {
            assertEquals(200, request(port, "GET", export + it, *session.headers).statusCode())
        }
    }

    /** 본문을 다 보내지 않은 요청은 답을 받지 못하고 자리를 잡고 있다. 자리는 넷이다. */
    @Test
    fun `fifth import at once is refused until one leaves`() {
        val waiting = List(5) { openUnfinished() }
        try {
            val refused = await { waiting.filter { it.getInputStream().available() > 0 }.takeIf { it.isNotEmpty() } }.single()
            val answer = refused.getInputStream().bufferedReader().readLine()
            assertTrue(" 409 " in answer, answer)
            assertError(409, "ANSWER_IN_PROGRESS", import("{}"))
            // 가져올 수 없는 사용자는 자리도 본문도 보기 전에 거절해, 자리를 차지하지 못한다
            assertError(403, "CHANNEL_ACCESS_DENIED", import("{}", pathOf(conversations.add().id)))
            assertError(404, "RESOURCE_NOT_FOUND", import("{}", pathOf(UUID.randomUUID())))
            (waiting - refused).first().close()
            // 끊긴 것을 서버가 알아챈 뒤에 자리가 빈다
            await { import("{}").takeIf { it.statusCode() != 409 } }.let {
                assertError(400, "VALIDATION_FAILED", it, "/importedFrom", "/question", "/answer")
            }
        } finally {
            waiting.forEach(Socket::close)
        }
    }

    /** 읽기 제한은 받을 때마다 새로 시작하므로, 한 바이트씩 계속 오는 본문은 전체 시간으로 끊는다. */
    @Test
    fun `slow or broken body is a bad request`() {
        val slow = object : InputStream() {
            private var left = 200

            override fun read() = error("쓰지 않는다")

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (left-- == 0) return -1
                Thread.sleep(5)
                buffer[offset] = ' '.code.toByte()
                return 1
            }
        }
        val broken = object : InputStream() {
            override fun read() = throw IOException("Connection reset")
        }
        listOf(slow to Duration.ofMillis(50), broken to Duration.ofMinutes(1)).forEach { (body, limit) ->
            val refused = assertThrows(InvalidRequestException::class.java) { readImport(body, limit) }.details.single()
            assertEquals("" to "본문이 제한 시간 안에 모두 오지 않았습니다", refused.path to refused.reason)
        }
    }

    /** 본문을 읽다 실패하면 Tomcat 이 먼저 응답을 닫아 둔다. 60초 동안 멈춘 본문도 같은 곳에서 끝난다. */
    @Test
    fun `body that ends early is a bad request without an error log`(output: CapturedOutput) {
        val before = output.all.length
        val response = openUnfinished().use {
            it.soTimeout = 10_000
            it.shutdownOutput()
            it.getInputStream().bufferedReader().readText()
        }
        assertTrue(response.startsWith("HTTP/1.1 400") && "VALIDATION_FAILED" in response, response)
        assertFalse(" ERROR " in output.all.substring(before), output.all)
    }

    private fun pathOf(conversation: UUID) = "/api/v1/conversations/$conversation/imports"

    private fun import(body: String, path: String = this.path) =
        request(port, "POST", path, *session.headers, "Idempotency-Key", randomKey(), body = body)

    /** 본문의 첫 바이트만 보낸다. */
    private fun openUnfinished() = Socket("127.0.0.1", port).apply {
        val head = listOf(
            "POST $path HTTP/1.1", "Host: 127.0.0.1", "Cookie: ${session.cookie}", "X-CSRF-Token: ${session.csrfToken}",
            "Idempotency-Key: ${randomKey()}", "Content-Type: application/json", "Content-Length: 100", "", "{",
        )
        getOutputStream().write(head.joinToString("\r\n").toByteArray())
    }

    private fun <T : Any> await(found: () -> T?): T {
        repeat(200) {
            found()?.let { return it }
            Thread.sleep(50)
        }
        error("10초 안에 일어나지 않았다")
    }
}
