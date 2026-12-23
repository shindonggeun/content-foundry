package foundry

import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.test.web.server.LocalServerPort

/** 인증 없이 열리는 경로는 health 조회 하나다. */
@ApiServerTest
class SecurityTest(@param:LocalServerPort private val port: Int) {
    @Test
    fun `health is public and hides component details`() {
        val response = request(port, "GET", "/actuator/health")
        assertEquals(200, response.statusCode())
        val body = Contracts.json.readTree(response.body())
        assertEquals("UP", body["status"].asString())
        assertEquals(emptySet<String>(), body.propertyNames().toSet() - setOf("status", "groups"))
    }

    // 마지막 줄은 방화벽이 거절해 오류 디스패치를 거친다
    @ParameterizedTest
    @CsvSource(
        "GET, /api/v1/channels",
        "POST, /api/v1/channels",
        "PATCH, /api/v1/contents/00000000-0000-4000-8000-000000000001",
        "DELETE, /api/v1/channels/00000000-0000-4000-8000-000000000001",
        "GET, /no-such-path",
        "GET, /",
        "GET, /error",
        "GET, /login",
        "GET, /actuator",
        "GET, /actuator/env",
        "GET, /actuator/health/liveness",
        "POST, /actuator/health",
        "GET, /api/v1/channels;x=1",
    )
    fun `everything else needs authentication`(method: String, path: String) = assertUnauthorized(method, path)

    @Test
    fun `unverified credentials are ignored`() {
        assertUnauthorized("GET", "/api/v1/channels", "Authorization", "Bearer not-a-real-token")
        assertUnauthorized("GET", "/api/v1/channels", "Authorization", "Basic dXNlcjpwYXNzd29yZA==")
    }

    @Test
    fun `trace id is created by the server`() {
        val sent = "11111111-1111-4111-8111-111111111111"
        val ids = List(2) { traceId(request(port, "GET", "/api/v1/channels", "X-Trace-Id", sent).body()) }
        assertNotEquals(ids[0], ids[1])
        assertEquals(false, sent in ids)
    }

    private fun assertUnauthorized(method: String, path: String, vararg headers: String) {
        val response = request(port, method, path, *headers)
        assertEquals(401, response.statusCode())
        assertEquals("Bearer", response.headers().firstValue("WWW-Authenticate").orElse(null))
        assertEquals(emptyList<String>(), response.headers().allValues("Set-Cookie"))
        val expected = """{"code":"AUTHENTICATION_REQUIRED","message":"인증이 필요합니다",""" +
            """"traceId":"${traceId(response.body())}","details":[]}"""
        assertEquals(Contracts.json.readTree(expected), Contracts.json.readTree(response.body()))
    }

    private fun traceId(body: String) = Contracts.json.readTree(body)["traceId"].asString()
}
