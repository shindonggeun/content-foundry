package foundry

import foundry.api.ApiErrorWriter
import foundry.api.HostFilter
import foundry.application.auth.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.Socket

/** 다른 이름이 127.0.0.1 을 가리켜도(DNS rebinding) 그 이름으로는 아무 경로도 열리지 않는다. */
@ApiServerTest
class HostFilterTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
    private val errors: ApiErrorWriter,
) {
    @ParameterizedTest
    @CsvSource(
        "GET, /actuator/health",
        "POST, /api/v1/auth/login",
        "GET, /api/v1/channels",
        "GET, /no-such-path",
        // Tomcat 이 먼저 거절해 오류 디스패치로 온다
        "TRACE, /",
    )
    fun `other names are refused on every path`(method: String, path: String) {
        val (status, body) = send("$method $path HTTP/1.1", "Host: attacker.example:$port", "Content-Length: 0")
        assertEquals(400, status)
        val error = Contracts.json.readTree(body)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("Error"), error))
        assertEquals("VALIDATION_FAILED", error["code"].asString())
        assertEquals(listOf("Host"), error["details"].values().map { it["path"].asString() })
        assertTrue("attacker" !in body, body)
    }

    @ParameterizedTest
    @ValueSource(strings = ["127.0.0.1.attacker.example", "localhost.attacker.example", "localhost.", "0.0.0.0", "[::1]"])
    fun `names that only look local are refused`(host: String) =
        assertEquals(400, send("GET /actuator/health HTTP/1.1", "Host: $host").first)

    @ParameterizedTest
    @ValueSource(strings = ["127.0.0.1", "localhost", "LOCALHOST:18080"])
    fun `allowed names work with any port and case`(host: String) =
        assertEquals(200, send("GET /actuator/health HTTP/1.1", "Host: $host").first)

    @Test
    fun `login with the right password opens no session`() {
        val user = store.addUser(passwords)
        val body = Contracts.json.writeValueAsString(mapOf("loginId" to user.loginId, "password" to user.password))
        val before = store.tokenHashes.toSet()
        val head = arrayOf("Content-Type: application/json", "Content-Length: ${body.length}")
        assertEquals(400, send("POST /api/v1/auth/login HTTP/1.1", "Host: attacker.example", *head, body = body).first)
        assertEquals(before, store.tokenHashes.toSet())
        // 같은 요청이 허용한 이름으로는 성공한다
        assertEquals(200, send("POST /api/v1/auth/login HTTP/1.1", "Host: localhost", *head, body = body).first)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "localhost:18080", "http://localhost", "*", "*.example.com", "localhost,"])
    fun `a list that can never match stops the start`(hosts: String) {
        assertThrows(IllegalStateException::class.java) { HostFilter(errors, hosts.split(",")) }
    }

    /** 앞단이 적는 헤더로는 이름을 바꿀 수 없다. */
    @Test
    fun `forwarded headers do not change the name`() {
        val spoofed = arrayOf("X-Forwarded-Host: localhost", "Forwarded: host=localhost")
        assertEquals(400, send("GET /actuator/health HTTP/1.1", "Host: attacker.example", *spoofed).first)
    }

    /** HttpClient 는 Host 를 바꾸지 못하게 막으므로 직접 보낸다. */
    private fun send(vararg head: String, body: String = ""): Pair<Int, String> = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 10_000
        val lines = head.toList() + listOf("Connection: close", "", body)
        socket.getOutputStream().write(lines.joinToString("\r\n").toByteArray())
        val response = socket.getInputStream().readBytes().decodeToString()
        val json = response.substringAfter("\r\n\r\n")
        response.split(" ")[1].toInt() to json.substring(json.indexOf('{'), json.lastIndexOf('}') + 1)
    }
}
