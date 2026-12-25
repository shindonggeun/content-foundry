package foundry

import foundry.api.TextField
import foundry.api.parseTextFields
import foundry.application.idempotency.requestHash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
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
    fun `stored hashes stay valid`() {
        // 값이 바뀌면 이미 저장한 요청의 재시도가 409 가 된다. 규칙을 바꾸려면 idem-v2 로 올린다
        assertEquals("7679ad7b8d9dca7e9e9e75b6508b9d92620298a6c855670614eaa854da177a60", base)
    }

    private fun hash(json: String) = requestHash(
        "POST", path, parseTextFields(json.toByteArray(), TextField("slug", 1..80), TextField("locale", 2..35)),
    )
}
