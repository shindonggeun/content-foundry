package foundry.global.idempotency

import foundry.global.web.InvalidRequestException
import foundry.global.web.TextField
import foundry.global.web.parseTextFields
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RequestHashTest {
    private val path = "/api/v1/channels"
    private val base = hash("""{"slug":"a-b","locale":"ko-KR"}""")

    @Test
    fun `json formatting does not change the hash`() {
        assertEquals(base, hash("""{"locale":"ko-KR","slug":"a-b"}"""))
        assertEquals(base, hash("{\n  \"slug\" : \"a-b\",\t\"locale\": \"ko-KR\" }\n"))
        assertEquals(base, hash("""{"slug":"\u0061-b","locale":"ko-KR"}"""))
    }

    @Test
    fun `method, path and every value change the hash`() {
        val fields = mapOf("slug" to "a-b", "locale" to "ko-KR")
        assertEquals(base, requestHash("POST", path, fields))
        val others = listOf(
            requestHash("PUT", path, fields),
            requestHash("POST", "$path/x", fields),
            requestHash("POST", path, fields + ("slug" to "a-c")),
            // 값은 다듬지 않는다
            requestHash("POST", path, fields + ("locale" to "ko-kr")),
            requestHash("POST", path, fields + ("locale" to " ko-KR")),
            requestHash("POST", path, mapOf("slug" to "ko-KR", "locale" to "a-b")),
            requestHash("POST", path),
        )
        assertEquals(others.size + 1, (others + base).toSet().size)
    }

    @Test
    fun `null and missing fields are the same`() {
        assertEquals(requestHash("POST", path, mapOf("a" to "1")), requestHash("POST", path, mapOf("a" to "1", "b" to null)))
        assertNotEquals(requestHash("POST", path, mapOf("a" to "1")), requestHash("POST", path, mapOf("a" to "1", "b" to "")))
    }

    @Test
    fun `optional field without a value is left out`() {
        fun parse(json: String) =
            parseTextFields(json.toByteArray(), TextField("title", 1..9), TextField("brief", 1..9, required = false))
        val expected = mapOf("title" to "a")
        assertEquals(expected, parse("""{"title":"a"}"""))
        assertEquals(expected, parse("""{"title":"a","brief":null}"""))
        assertEquals(expected + ("brief" to "b"), parse("""{"title":"a","brief":"b"}"""))
        // 값이 있으면 필수 필드와 똑같이 검사하고, 필수 필드의 null 은 여전히 틀린 값이다
        val wrong = mapOf(
            """{"title":"a","brief":""}""" to "/brief",
            """{"title":"a","brief":1}""" to "/brief",
            """{"title":null}""" to "/title",
        )
        wrong.forEach { (json, path) ->
            val failure = assertThrows(InvalidRequestException::class.java) { parse(json) }
            assertEquals(listOf(path), failure.details.map { it.path })
        }
    }

    /** 필드가 생기기 전에 저장한 요청은 그 필드를 보내지 않은 요청과 같아야 한다. */
    @Test
    fun `null is kept apart from a missing field when it means something`() {
        fun parse(json: String) = parseTextFields(
            json.toByteArray(), TextField("title", 1..9), TextField("brief", 1..9, required = false),
            TextField("seen", 1..3, required = false, nullText = "none"),
        )
        val sent = mapOf("title" to "a")
        assertEquals(sent, parse("""{"title":"a"}"""))
        assertEquals(sent + ("seen" to "none"), parse("""{"title":"a","brief":null,"seen":null}"""))
        assertEquals(sent + ("seen" to "b"), parse("""{"title":"a","seen":"b"}"""))
        // null 을 적는 글자는 검사를 지나지 못하는 값이라 보낸 문자열과 섞이지 않는다
        val failure = assertThrows(InvalidRequestException::class.java) { parse("""{"title":"a","seen":"none"}""") }
        assertEquals(listOf("/seen"), failure.details.map { it.path })
    }

    @Test
    fun `stored hashes stay valid`() {
        // 값이 바뀌면 이미 저장한 요청의 재시도가 409 가 된다. 규칙을 바꾸려면 idem-v2 로 올린다
        assertEquals("7679ad7b8d9dca7e9e9e75b6508b9d92620298a6c855670614eaa854da177a60", base)
    }

    private fun hash(json: String) = requestHash(
        "POST", path, parseTextFields(json.toByteArray(), TextField("slug", 1..80), TextField("locale", 2..35)),
    )
}
