package foundry

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** Docker 없이 앱 기동과 공개 경로를 확인한다. PostgreSQL migration 은 [PostgresMigrationTest] 가 본다. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "DB_URL=jdbc:h2:mem:startup;MODE=PostgreSQL",
        "DB_USERNAME=sa",
        "DB_PASSWORD=",
        "spring.flyway.enabled=false",
    ],
)
class ApiStartupTest(@param:LocalServerPort private val port: Int) {
    @Test
    fun `only health is exposed`() {
        assertEquals(200, status("/actuator/health"))
        assertEquals(404, status("/actuator/env"))
    }

    private fun status(path: String): Int = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).build(),
        HttpResponse.BodyHandlers.discarding(),
    ).statusCode()
}
