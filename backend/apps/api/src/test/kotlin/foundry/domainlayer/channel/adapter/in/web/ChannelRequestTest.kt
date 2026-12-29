package foundry.domainlayer.channel.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.TestSession
import foundry.support.assertError
import foundry.support.randomKey
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.http.HttpResponse
import java.util.UUID

/**
 * 채널 이름의 형식. 형식이 맞으면 만들기는 관리자가 아니라서 403 이고, 바꾸기는 H2 에 테이블이 없어 500 이다.
 */
@ApiServerTest
class ChannelRequestTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    private lateinit var session: TestSession
    private val path = "/api/v1/channels/${UUID.randomUUID()}"

    @BeforeEach
    fun login() {
        session = store.addUser(passwords).openSession(port)
    }

    /** [name] 은 JSON 문자열의 따옴표 안에 그대로 넣는다. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "", " ", """\u3000\u00A0""", """두\n줄""", """가\t나""", """가\u0000""", """가\uD83C""",
            // 글의 방향을 뒤집는 글자, 보이지 않는 태그 문자, 자모로 풀어 쓴 "한글"
            """가\u202E나""", """가\uDB40\uDC41""", """\u1112\u1161\u11AB\u1100\u1173\u11AF""",
        ],
    )
    fun `names that cannot be kept as sent are refused`(name: String) = assertRefused("\"$name\"")

    @ParameterizedTest
    @ValueSource(strings = ["1", "true", """["이름"]""", """{"ko":"이름"}"""])
    fun `name must be a string`(name: String) = assertRefused(name)

    @Test
    fun `length counts code points`() {
        listOf("가", "\uD83C\uDFAC").forEach {
            assertRefused("\"${it.repeat(101)}\"")
            assertAccepted("\"${it.repeat(100)}\"")
        }
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{} | /name""",
            """{"name":null} | /name""",
            """{"name":"이름","slug":"new-slug"} | /slug""",
            """{"zoneId":"Asia/Seoul","version":1} | /name,/zoneId,/version""",
        ],
    )
    fun `only the name can be changed and it must be sent`(body: String, paths: String) {
        val expected = paths.split(",").toSet()
        val schema = Contracts.openApiSchema("ChannelUpdate")
        assertEquals(expected, Contracts.violations(schema, Contracts.json.readTree(body)))
        assertError(400, "VALIDATION_FAILED", rename(body), *expected.toTypedArray())
    }

    @Test
    fun `name may be left out or null when creating`() {
        listOf("", ""","name":null""").forEach { assertError(403, "CHANNEL_ACCESS_DENIED", create(it)) }
    }

    @Test
    fun `session, csrf token and channel id are checked`() {
        val body = """{"name":"이름"}"""
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "PATCH", path, body = body))
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "PATCH", path, "Cookie", session.cookie, body = body))
        listOf("1-1-1-1-1", path.substringAfterLast('/').uppercase()).forEach {
            val response = request(port, "PATCH", "/api/v1/channels/$it", *session.headers, body = body)
            assertError(400, "VALIDATION_FAILED", response, "channelId")
        }
    }

    private fun assertRefused(name: String) = listOf(create(""","name":$name"""), rename("""{"name":$name}""")).forEach {
        assertError(400, "VALIDATION_FAILED", it, "/name")
    }

    private fun assertAccepted(name: String) {
        assertError(403, "CHANNEL_ACCESS_DENIED", create(""","name":$name"""))
        assertError(500, "INTERNAL_ERROR", rename("""{"name":$name}"""))
    }

    private fun create(more: String): HttpResponse<String> = request(
        port, "POST", "/api/v1/channels", *session.headers, "Idempotency-Key", randomKey(),
        body = """{"slug":"science","locale":"ko-KR","zoneId":"Asia/Seoul"$more}""",
    )

    private fun rename(body: String) = request(port, "PATCH", path, *session.headers, body = body)
}
