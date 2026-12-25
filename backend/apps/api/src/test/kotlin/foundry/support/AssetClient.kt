package foundry.support

import org.junit.jupiter.api.Assertions.assertEquals
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.random.Random

private val client: HttpClient = HttpClient.newHttpClient()

fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** 형식의 시작 바이트 뒤에 임의 바이트를 붙인 파일. 재생되는 파일은 아니다. */
class TestFile(val kind: String, val mediaType: String, val bytes: ByteArray, val durationMs: Int? = null) {
    val sha256 = sha256(bytes)

    companion object {
        fun mp4(size: Int = 300_000) =
            TestFile("VIDEO", "video/mp4", "\u0000\u0000\u0000\u0018ftypisom".toByteArray() + Random.nextBytes(size - 12), 5000)

        fun png(size: Int = 5_000) =
            TestFile("IMAGE", "image/png", "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1) + Random.nextBytes(size - 8))

        fun srt() = TestFile("CAPTION", "application/x-subrip", "1\n00:00:00,000 --> 00:00:01,000\n안녕\n".toByteArray())
    }
}

/** 한 사용자로 파일 API 를 부른다. */
class AssetClient(private val port: Int, val session: TestSession) {
    /** [changes] 로 접수 값을 바꾼다. null 이면 그 필드를 뺀다. */
    fun create(
        channel: UUID,
        file: TestFile,
        key: String = randomKey(),
        changes: Map<String, Any?> = emptyMap(),
    ): HttpResponse<String> {
        val body = mapOf(
            "channelId" to "$channel", "kind" to file.kind, "mediaType" to file.mediaType, "sizeBytes" to file.bytes.size,
            "sha256" to file.sha256, "durationMs" to file.durationMs, "sourceNote" to "테스트 생성",
        ) + changes
        return request(
            port, "POST", "/api/v1/assets/uploads", *session.headers, "Idempotency-Key", key,
            body = Contracts.json.writeValueAsString(body.filterValues { it != null }),
        )
    }

    fun created(channel: UUID, file: TestFile): UUID = UUID.fromString(create(channel, file).asset(201)["assetId"].asString())

    fun put(asset: UUID, bytes: ByteArray): HttpResponse<String> = client.send(
        put(asset).PUT(BodyPublishers.ofByteArray(bytes)).build(), BodyHandlers.ofString(),
    )

    fun put(asset: UUID): HttpRequest.Builder =
        HttpRequest.newBuilder(uri("/$asset/content")).headers(*session.headers)

    fun uploaded(channel: UUID, file: TestFile): UUID = created(channel, file).also {
        val response = put(it, file.bytes)
        assertEquals(204, response.statusCode(), response.body())
    }

    fun complete(asset: UUID, key: String = randomKey()): HttpResponse<String> =
        request(port, "POST", "/api/v1/assets/$asset/complete", *session.headers, "Idempotency-Key", key)

    /** 확정까지 마친 파일. */
    fun imported(channel: UUID, file: TestFile): UUID = uploaded(channel, file).also { complete(it).asset(200) }

    fun get(asset: UUID): HttpResponse<String> = request(port, "GET", "/api/v1/assets/$asset", *session.headers)

    /** [headers] 는 이름과 값을 번갈아 적는다. 조회에는 쿠키만 있으면 된다. */
    fun content(asset: UUID, vararg headers: String, method: String = "GET", query: String = ""): HttpResponse<ByteArray> =
        client.send(contentRequest(asset, *headers, method = method, query = query), BodyHandlers.ofByteArray())

    /** 오류 본문을 볼 때 쓴다. */
    fun contentText(asset: UUID, vararg headers: String): HttpResponse<String> =
        client.send(contentRequest(asset, *headers), BodyHandlers.ofString())

    fun contentRequest(asset: UUID, vararg headers: String, method: String = "GET", query: String = ""): HttpRequest =
        HttpRequest.newBuilder(uri("/$asset/content$query")).method(method, BodyPublishers.noBody())
            .headers("Cookie", session.cookie, *headers).build()

    private fun uri(path: String) = URI.create("http://127.0.0.1:$port/api/v1/assets$path")
}

/** 상태와 `Asset` 스키마를 확인하고 본문을 돌려준다. */
fun HttpResponse<String>.asset(status: Int): JsonNode {
    assertEquals(status, statusCode(), body())
    val body = Contracts.json.readTree(body())
    assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("Asset"), body))
    return body
}

fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)
