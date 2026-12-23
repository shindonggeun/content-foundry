package foundry.support

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse

/** Docker 없이 H2 로 API 서버를 띄운다. 역할을 고정해 backend/.env 의 영향을 받지 않는다. */
@Target(AnnotationTarget.CLASS)
@ActiveProfiles("api")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "DB_URL=jdbc:h2:mem:startup;MODE=PostgreSQL",
        "DB_USERNAME=sa",
        "DB_PASSWORD=",
        "spring.flyway.enabled=false",
    ],
)
annotation class ApiServerTest

private val client: HttpClient = HttpClient.newHttpClient()

fun request(port: Int, method: String, path: String, vararg headers: String): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .method(method, BodyPublishers.noBody())
    if (headers.isNotEmpty()) request.headers(*headers)
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
}
