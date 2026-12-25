package foundry

import foundry.application.auth.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.TestSession
import foundry.support.assertError
import foundry.support.createChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.sendHead
import foundry.support.startDiscovery
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/** 로그인한 사용자가 받는 오류도 모두 `Error` 스키마를 따른다. */
@ApiServerTest
class ApiErrorContractTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    private lateinit var admin: TestSession
    private val valid = """{"slug":"it-science","locale":"ko-KR","zoneId":"Asia/Seoul"}"""

    @BeforeEach
    fun login() {
        admin = store.addUser(passwords, admin = true).openSession(port)
    }

    @ParameterizedTest
    @CsvSource(
        "GET, /no-such-path",
        "GET, /",
        "GET, /error",
        "GET, /actuator/env",
        "GET, /api/v1/auth/login",
        "DELETE, /api/v1/channels",
        "POST, /actuator/health",
    )
    fun `unknown paths and methods are not found`(method: String, path: String) =
        assertError(404, "RESOURCE_NOT_FOUND", request(port, method, path, *admin.headers))

    @Test
    fun `request rejected by the firewall is a bad request`() =
        assertError(400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/channels;x=1", *admin.headers))

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'' | ''""",
            """'{' | ''""",
            """'[]' | ''""",
            """'null' | ''""",
            """'{"slug":"a"} {}' | ''""",
            """'{"slug":"a","slug":"b","locale":"ko-KR","zoneId":"Asia/Seoul"}' | ''""",
            """'{}' | '/slug,/locale,/zoneId'""",
            """'{"slug":"a","locale":null,"zoneId":1}' | '/locale,/zoneId'""",
            """'{"slug":"a","locale":"ko-KR","zoneId":"Asia/Seoul","x/y":1}' | '/x~1y'""",
            """'{"slug":"Not Valid","locale":"k","zoneId":""}' | '/slug,/locale,/zoneId'""",
            """'{"slug":"a\n","locale":"ko-KR","zoneId":"Asia/Seoul"}' | '/slug'""",
        ],
    )
    fun `malformed bodies name every wrong field`(body: String, paths: String) =
        assertError(400, "VALIDATION_FAILED", post(body), *paths.split(",").toTypedArray())

    @Test
    fun `unknown fields are reported up to a limit`() {
        val fields = (10..99).joinToString(",") { "\"x$it\":1" }
        val response = post("""{"slug":"Not Valid",$fields}""")
        val reported = (10..19).map { "/x$it" } + listOf("/slug", "/locale", "/zoneId")
        assertError(400, "VALIDATION_FAILED", response, *reported.toTypedArray())
    }

    @Test
    fun `oversized body and other content types are refused`() {
        assertError(400, "VALIDATION_FAILED", post(valid + " ".repeat(64 * 1024)), "")
        val headers = arrayOf(*admin.headers, "Idempotency-Key", randomKey())
        listOf("text/plain", "application/x-www-form-urlencoded").forEach {
            val response = request(port, "POST", "/api/v1/channels", *headers, body = valid, contentType = it)
            assertError(400, "VALIDATION_FAILED", response)
        }
    }

    @Test
    fun `one well formed idempotency key is required`() {
        listOf(
            emptyList(),
            listOf(randomKey(), randomKey()),
            listOf("short"),
            listOf("k".repeat(129)),
            listOf("has space in it"),
        ).forEach { keys ->
            val headers = admin.headers + keys.flatMap { listOf("Idempotency-Key", it) }
            val response = request(port, "POST", "/api/v1/channels", *headers, body = valid)
            assertError(400, "VALIDATION_FAILED", response, "Idempotency-Key")
        }
    }

    /** H2 에는 테이블이 없어서, 조회까지 가면 500 이다. */
    @ParameterizedTest
    @ValueSource(strings = ["not-a-uuid", "1-1-1-1-1", "00000000-0000-4000-8000-00000000000A", "%20"])
    fun `path ids are lower case uuids`(id: String) {
        assertError(400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/jobs/$id", *admin.headers), "jobId")
        assertError(400, "VALIDATION_FAILED", startDiscovery(port, admin, id), "channelId")
        listOf("GET" to "", "GET" to "/content", "PUT" to "/content", "POST" to "/complete").forEach { (method, path) ->
            val response = request(port, method, "/api/v1/assets/$id$path", *admin.headers, "Idempotency-Key", randomKey())
            assertError(400, "VALIDATION_FAILED", response, "assetId")
        }
    }

    /** 정상 본문에서 적은 필드만 바꾼다. 첫 줄은 빈 본문이다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/channelId,/kind,/mediaType,/sizeBytes,/sha256,/sourceNote'""",
            """'{"channelId":"1-1-1-1-1","kind":"TEXT","mediaType":"","sha256":"ABC"}' | '/channelId,/kind,/mediaType,/sha256'""",
            """'{"sizeBytes":0,"durationMs":0,"sourceNote":" "}' | '/sizeBytes,/durationMs,/sourceNote'""",
            """'{"sizeBytes":"1","durationMs":true}' | '/sizeBytes,/durationMs'""",
            """'{"sizeBytes":1.0,"durationMs":null}' | '/sizeBytes,/durationMs'""",
            """'{"sizeBytes":99999999999999999999,"durationMs":2147483648}' | '/sizeBytes,/durationMs'""",
            // PostgreSQL 이 저장하지 못하는 글자
            """'{"sourceNote":"a\u0000b"}' | '/sourceNote'""",
            """'{"sourceNote":"a\ud800b"}' | '/sourceNote'""",
        ],
    )
    fun `malformed asset fields are named`(fields: String, paths: String) {
        val valid = Contracts.json.readTree(
            """{"channelId":"${UUID.randomUUID()}","kind":"IMAGE","mediaType":"image/png","sizeBytes":1,""" +
                """"sha256":"${"a".repeat(64)}","sourceNote":"출처 \ud83c\udfac\n둘째 줄"}""",
        ) as ObjectNode
        val changed = if (fields == "{}") Contracts.json.createObjectNode() else valid.setAll(Contracts.json.readTree(fields) as ObjectNode)
        // 짝 없는 surrogate 는 UTF-8 로 보낼 수 없어 이스케이프로 적는다
        val body = Contracts.json.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII).writeValueAsString(changed)
        val headers = arrayOf(*admin.headers, "Idempotency-Key", randomKey())
        val response = request(port, "POST", "/api/v1/assets/uploads", *headers, body = body)
        assertError(400, "VALIDATION_FAILED", response, *paths.split(",").toTypedArray())
    }

    @Test
    fun `upload needs a content length`() {
        val upload = "PUT /api/v1/assets/${UUID.randomUUID()}/content HTTP/1.1"
        val session = arrayOf("Cookie: ${admin.cookie}", "X-CSRF-Token: ${admin.csrfToken}")
        listOf("Transfer-Encoding: chunked", "Content-Length: 0").forEach {
            val response = sendHead(port, upload, *session, it)
            assertTrue(response.startsWith("HTTP/1.1 400 ") && "\"Content-Length\"" in response, response)
        }
    }

    @Test
    fun `discovery needs an idempotency key`() {
        val path = "/api/v1/channels/${UUID.randomUUID()}/discovery-runs"
        assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *admin.headers), "Idempotency-Key")
    }

    @ParameterizedTest
    @CsvSource(
        "limit=0, limit",
        "limit=101, limit",
        "limit=ten, limit",
        "limit=, limit",
        "limit=1&limit=2, limit",
        "cursor=, cursor",
        "cursor=Not%20Valid, cursor",
    )
    fun `list parameters are checked`(query: String, path: String) =
        assertError(400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/channels?$query", *admin.headers), path)

    @Test
    fun `undecodable query is a bad request`() {
        val response = sendHead(port, "GET /api/v1/channels?cursor=%zz HTTP/1.1", "Cookie: ${admin.cookie}")
        assertTrue(response.startsWith("HTTP/1.1 400 ") && "VALIDATION_FAILED" in response, response)
    }

    @Test
    fun `login body is checked before the password is compared`() {
        listOf(
            """{"loginId":"local-admin"}""" to arrayOf("/password"),
            """{"loginId":"no spaces","password":"x"}""" to arrayOf("/loginId"),
            // 한글은 한 글자가 3바이트다
            """{"loginId":"local-admin","password":"${"가".repeat(25)}"}""" to arrayOf("/password"),
            """{"loginId":"local-admin","password":"x","admin":true}""" to arrayOf("/admin"),
        ).forEach { (body, paths) ->
            assertError(400, "VALIDATION_FAILED", request(port, "POST", "/api/v1/auth/login", body = body), *paths)
        }
    }

    @Test
    fun `only an admin creates channels but the format is checked first`() {
        val member = store.addUser(passwords).openSession(port)
        assertError(403, "CHANNEL_ACCESS_DENIED", createChannel(port, member))
        assertError(400, "VALIDATION_FAILED", createChannel(port, member, slug = "Not Valid"), "/slug")
    }

    @Test
    fun `server errors hide the cause`() {
        // H2 에는 channels 테이블이 없다
        val query = request(port, "GET", "/api/v1/channels", *admin.headers)
        assertError(500, "INTERNAL_ERROR", query)
        assertFalse("channel_members" in query.body())

        store.unavailable = true
        val session = try {
            request(port, "GET", "/api/v1/channels", *admin.headers)
        } finally {
            store.unavailable = false
        }
        assertError(500, "INTERNAL_ERROR", session)
    }

    private fun post(body: String) =
        request(port, "POST", "/api/v1/channels", *admin.headers, "Idempotency-Key", randomKey(), body = body)
}
