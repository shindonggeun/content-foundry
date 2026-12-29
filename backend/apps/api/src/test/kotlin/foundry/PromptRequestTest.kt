package foundry

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.conversation.adapter.`in`.web.readMessage
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.TestSession
import foundry.support.assertError
import foundry.support.randomKey
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.mock.web.MockHttpServletRequest
import java.util.UUID

/** 템플릿, 말투, 템플릿으로 보내는 메시지의 형식. H2 에는 테이블이 없어서, 형식이 맞으면 조회까지 가서 500 이다. */
@ApiServerTest
class PromptRequestTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    private lateinit var session: TestSession
    private val id = UUID.randomUUID()
    private val templates = "/api/v1/channels/$id/prompt-templates"
    private val template = "/api/v1/prompt-templates/$id"
    private val preview = "$template/versions/1/preview"
    private val style = "/api/v1/channels/$id/writing-style"
    private val messages = "/api/v1/conversations/$id/messages"

    @BeforeEach
    fun login() {
        session = store.addUser(passwords).openSession(port)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/name,/body'""",
            """'{"name":"두\n줄","body":" \n\t"}' | '/name,/body'""",
            """'{"name":" ","body":1,"version":1}' | '/name,/body,/version'""",
            """'{"name":"이름","body":"a\rb"}' | '/body'""",
        ],
    )
    fun `template fields are checked`(body: String, paths: String) {
        listOf(send("POST", templates, body), send("PUT", template, body)).forEach {
            assertError(400, "VALIDATION_FAILED", it, *paths.split(",").toTypedArray())
        }
    }

    @Test
    fun `template lengths count code points`() {
        fun body(name: Int, body: Int) = Contracts.json.writeValueAsString(
            mapOf("name" to "\uD83C\uDFAC".repeat(name), "body" to "\uD83C\uDFAC".repeat(body)),
        )
        assertError(400, "VALIDATION_FAILED", send("POST", templates, body(101, 6001)), "/name", "/body")
        assertError(500, "INTERNAL_ERROR", send("POST", templates, body(100, 6000)))
    }

    /** 처음 저장하는 말투만 `"0"` 을 받는다. */
    @Test
    fun `one strong etag is required`() {
        val values = """{"name":"이름","body":"본문"}"""
        val tone = """{"tone":"말투","audience":"시청자","avoid":[]}"""
        listOf("0", "\"01\"", "\"-1\"", "W/\"1\"", "*").forEach {
            assertError(400, "VALIDATION_FAILED", send("PUT", template, values, ifMatch = it), "If-Match")
            assertError(400, "VALIDATION_FAILED", send("PUT", style, tone, ifMatch = it), "If-Match")
        }
        assertError(400, "VALIDATION_FAILED", send("PUT", template, values, ifMatch = "\"0\""), "If-Match")
        assertError(500, "INTERNAL_ERROR", send("PUT", style, tone, ifMatch = "\"0\""))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/tone,/audience,/avoid'""",
            """'{"tone":" ","audience":"a\tb","avoid":null}' | '/tone,/audience,/avoid'""",
            """'{"tone":"a","audience":"b","avoid":"c"}' | '/avoid'""",
            """'{"tone":"a","audience":"b","avoid":["c","c"]}' | '/avoid'""",
            """'{"tone":"a","audience":"b","avoid":["두\n줄"]}' | '/avoid'""",
            """'{"tone":"a","audience":"b","avoid":[null]}' | '/avoid'""",
            """'{"tone":"a","audience":"b","avoid":[],"length":45}' | '/length'""",
        ],
    )
    fun `style fields are checked`(body: String, paths: String) =
        assertError(400, "VALIDATION_FAILED", send("PUT", style, body), *paths.split(",").toTypedArray())

    @Test
    fun `style has limits`() {
        fun body(tone: Int, audience: Int, avoid: Int, length: Int) = Contracts.json.writeValueAsString(
            mapOf(
                "tone" to "가".repeat(tone), "audience" to "가".repeat(audience),
                "avoid" to List(avoid) { "가".repeat(length - 2) + "%02d".format(it) },
            ),
        )
        assertError(500, "INTERNAL_ERROR", send("PUT", style, body(1000, 500, 20, 100)))
        assertError(400, "VALIDATION_FAILED", send("PUT", style, body(1001, 501, 21, 100)), "/tone", "/audience", "/avoid")
        assertError(400, "VALIDATION_FAILED", send("PUT", style, body(1, 1, 1, 101)), "/avoid")
    }

    @Test
    fun `hidden characters are refused in shared text`() {
        for (hidden in listOf("\u202E", "\u2066", String(Character.toChars(0xE0041)))) {
            val text = Contracts.json.writeValueAsString("첫 줄${hidden}끝")
            assertError(
                400, "VALIDATION_FAILED", send("POST", templates, """{"name":$text,"body":$text}"""), "/name", "/body",
            )
            assertError(
                400, "VALIDATION_FAILED", send("PUT", style, """{"tone":$text,"audience":$text,"avoid":[$text]}"""),
                "/tone", "/audience", "/avoid",
            )
        }
        // 이모지를 잇는 폭 없는 글자는 받는다
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69"
        assertError(500, "INTERNAL_ERROR", send("POST", templates, """{"name":"$family","body":"$family"}"""))
    }

    /** `{T}` 는 올바른 templateId 다. 계약도 같은 본문을 거절한다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{"text":"질문","template":{"templateId":"{T}","version":1,"variables":{}}}' | '/template'""",
            """'{"text":"질문","template":null}' | '/template'""",
            """'{"template":null}' | '/template'""",
            """'{"template":[],"x":1}' | '/template,/x'""",
            """'{"template":{}}' | '/template/templateId,/template/version,/template/variables'""",
            """'{"template":{"templateId":"1","version":0,"variables":[],"textHash":"A","x/y":1}}' | '/template/templateId,/template/version,/template/variables,/template/textHash,/template/x~1y'""",
            """'{"template":{"templateId":"{T}","version":1.0,"variables":{"이 름":"a"}}}' | '/template/version,/template/variables'""",
            """'{"template":{"templateId":"{T}","version":1,"variables":{"가":"","나":1,"다":null,"라":"a\u0000","마":"값"}}}' | '/template/variables/가,/template/variables/나,/template/variables/다,/template/variables/라'""",
        ],
    )
    fun `template messages name every wrong field`(body: String, paths: String) {
        val sent = body.replace("{T}", "$id")
        val contract = Contracts.violations(Contracts.openApiSchema("MessageCreate"), Contracts.json.readTree(sent))
        assertTrue(contract.isNotEmpty(), sent)
        assertError(400, "VALIDATION_FAILED", send("POST", messages, sent), *paths.split(",").toTypedArray())
    }

    @Test
    fun `values on the edge pass the format check`() {
        val variables = (1..20).associate { "변수_$it".padEnd(30, 'x') to "가\n\t".padEnd(if (it == 1) 5000 else 3, 'x') }
        fun message(variables: Map<String, String>, textHash: String?) = Contracts.json.writeValueAsString(
            mapOf("template" to mapOf("templateId" to id, "version" to 1, "variables" to variables, "textHash" to textHash)),
        )
        listOf(message(variables, "0a".repeat(32)), message(emptyMap(), null)).forEach {
            val contract = Contracts.violations(Contracts.openApiSchema("MessageCreate"), Contracts.json.readTree(it))
            assertEquals(emptySet<String>(), contract)
            assertError(500, "INTERNAL_ERROR", send("POST", messages, it))
        }
        val many = message(variables + ("하나더" to "값"), null)
        assertError(400, "VALIDATION_FAILED", send("POST", messages, many), "/template/variables")
        val long = message(mapOf("가" to "나".repeat(5001)), null)
        assertError(400, "VALIDATION_FAILED", send("POST", messages, long), "/template/variables/가")
    }

    /** 저장된 요청 해시가 이 이름과 값으로 만들어졌다. 바꾸면 배포 전에 보낸 요청의 재전송이 409 가 된다. */
    @Test
    fun `every value of the message is in the request hash`() {
        fun fields(body: String) =
            MockHttpServletRequest().apply { setContent(body.toByteArray()) }.readMessage().fields
        assertEquals(mapOf("text" to " 질문\n"), fields("""{"text":" 질문\n"}"""))
        val hash = "0a".repeat(32)
        assertEquals(
            mapOf(
                "template/templateId" to "$id", "template/version" to "2", "template/textHash" to hash,
                "template/variables/주제" to "달", "template/variables/version" to "3",
            ),
            fields(
                """{"template":{"templateId":"$id","version":2,"variables":{"주제":"달","version":"3"},"textHash":"$hash"}}""",
            ),
        )
    }

    /** 쓰는 것이 없는 미리보기만 멱등 키 없이 받는다. */
    @Test
    fun `preview needs variables but no idempotency key`() {
        fun preview(body: String) = request(port, "POST", preview, *session.headers, body = body)
        assertError(400, "VALIDATION_FAILED", preview("""{"x":1}"""), "/x", "/variables")
        assertError(400, "VALIDATION_FAILED", preview("""{"variables":{"가":" "}}"""), "/variables/가")
        assertError(500, "INTERNAL_ERROR", preview("""{"variables":{}}"""))
        val created = request(port, "POST", templates, *session.headers, body = """{"name":"이름","body":"본문"}""")
        assertError(400, "VALIDATION_FAILED", created, "Idempotency-Key")
    }

    @Test
    fun `path and list parameters are checked`() {
        fun get(path: String) = request(port, "GET", path, *session.headers)
        listOf("0", "01", "-1", "one").forEach {
            assertError(400, "VALIDATION_FAILED", get("$template/versions/$it"), "version")
        }
        listOf("archived=1", "archived=", "archived=TRUE", "cursor=1", "limit=101").forEach {
            assertError(400, "VALIDATION_FAILED", get("$templates?$it"), it.substringBefore('='))
        }
        assertError(400, "VALIDATION_FAILED", get("/api/v1/prompt-templates/1-1-1-1-1"), "templateId")
        listOf("PUT", "DELETE").forEach {
            val refused = request(port, it, "/api/v1/prompt-templates/1-1-1-1-1/archive", *session.headers)
            assertError(400, "VALIDATION_FAILED", refused, "templateId")
        }
        assertError(400, "VALIDATION_FAILED", get("/api/v1/channels/1-1-1-1-1/writing-style"), "channelId")
    }

    private fun send(method: String, path: String, body: String, ifMatch: String = "\"1\"") = request(
        port, method, path, *session.headers, "If-Match", ifMatch, "Idempotency-Key", randomKey(), body = body,
    )
}
