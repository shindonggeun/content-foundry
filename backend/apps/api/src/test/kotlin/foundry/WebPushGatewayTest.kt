package foundry

import com.sun.net.httpserver.HttpExchange
import foundry.adapter.push.P256
import foundry.adapter.push.VapidPublicKey
import foundry.adapter.push.VapidSigner
import foundry.adapter.push.WebPushGateway
import foundry.adapter.push.webPushGateway
import foundry.application.notification.NotificationKind
import foundry.application.notification.PushGateway
import foundry.application.notification.PushMessage
import foundry.application.notification.PushOutcome
import foundry.application.notification.PushTarget
import foundry.support.Contracts
import foundry.support.FakePushServer
import foundry.support.TestDevice
import foundry.support.TestVapid
import foundry.support.answer
import foundry.support.message
import foundry.support.offCurve
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.security.Signature
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** P3-09, P3-11: 가짜 푸시 서비스로 보낸 요청과 응답 처리. 실제 푸시 서비스에는 보내지 않는다. */
class WebPushGatewayTest {
    private val server = FakePushServer()
    private val device = TestDevice.random()
    private val vapid = TestVapid()
    private var now = Instant.parse("2026-12-27T00:00:00Z")
    private val signer = VapidSigner(vapid.publicKey, vapid.privateKey, vapid.subject) { now }
    private val gateway = gateway(Duration.ofSeconds(10))
    private val message = PushMessage(UUID.randomUUID(), NotificationKind.FIRST_REVIEW_READY)

    @AfterEach
    fun close() = server.close()

    @ParameterizedTest
    @EnumSource(NotificationKind::class)
    fun `device opens a fixed text that matches the contract`(kind: NotificationKind) {
        val message = PushMessage(UUID.randomUUID(), kind)
        assertEquals(PushOutcome.Delivered, gateway.send(device.target(server.endpoint()), message, TTL))
        val opened = server.received.single().message(device)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema("push-message-v1.schema.json"), opened))
        val expected = mapOf(
            "id" to "${message.id}", "kind" to kind.name, "body" to kind.text,
            "url" to "/notifications/${message.id}", "tag" to "${message.id}",
        )
        assertEquals(expected, expected.mapValues { (name, _) -> opened[name].asString() })
    }

    @Test
    fun `request carries the web push headers`() {
        val endpoint = server.endpoint()
        gateway.send(device.target(endpoint), message, Duration.ofSeconds(3599))
        val request = server.received.single()
        assertEquals(URI(endpoint).path, request.path)
        val expected = mapOf(
            "TTL" to "3599",
            "Urgency" to "normal",
            "Topic" to "${message.id}".replace("-", ""),
            "Content-Encoding" to "aes128gcm",
            "Content-Type" to "application/octet-stream",
        )
        assertEquals(expected, expected.mapValues { (name, _) -> request.header(name) })
        // RFC 8030: Topic 은 base64url 글자로 32자까지다
        assertTrue(Regex("[0-9a-f]{32}").matches(expected.getValue("Topic")))
        assertTrue(request.body.size < 4096)

        gateway.send(device.target(endpoint), message, Duration.ofMillis(10))
        assertEquals("1", server.received.last().header("TTL"), "0 이면 지금 연결된 기기만 받는다")
    }

    @Test
    fun `server proves itself with a signed token for that service`() {
        gateway.send(device.target(server.endpoint()), message, TTL)
        val (token, key) = AUTHORIZATION.matchEntire(server.received.single().header("Authorization")!!)!!.destructured
        assertEquals(vapid.publicKey, key)
        val (header, claims, signature) = token.split('.')
        assertEquals(mapOf("typ" to "JWT", "alg" to "ES256"), json(header))
        val expiresAt = now.plus(Duration.ofHours(12)).epochSecond.toString()
        assertEquals(mapOf("aud" to server.origin, "exp" to expiresAt, "sub" to vapid.subject), json(claims))
        val verified = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(P256.publicKey(P256.bytes(key)))
            update("$header.$claims".toByteArray())
            verify(P256.bytes(signature))
        }
        assertTrue(verified)
    }

    /** API 가 구독에 저장한 지문과 보내는 쪽의 지문이 다르면 모든 푸시가 `VAPID_KEY_MISMATCH` 로 끝난다. */
    @Test
    fun `api and orchestrator name the same key alike`() {
        assertEquals(signer.keyId, VapidPublicKey(vapid.publicKey).serverKeyId)
        assertNotEquals(signer.keyId, VapidPublicKey(TestVapid().publicKey).serverKeyId)
    }

    /** Apple 은 한 시간에 한 번보다 자주 만든 토큰을 거절한다. */
    @Test
    fun `token is reused for hours and separate for each service`() {
        fun token(endpoint: String) = signer.authorization(URI(endpoint))
        val first = token("https://fcm.googleapis.com/a")
        now = now.plus(Duration.ofHours(6)).minusSeconds(1)
        assertEquals(first, token("https://fcm.googleapis.com/b"))
        val other = token("https://web.push.apple.com/a")
        assertNotEquals(first, other)
        now = now.plusSeconds(1)
        assertNotEquals(first, token("https://fcm.googleapis.com/a"))
        assertEquals(other, token("https://web.push.apple.com/a"))
    }

    @ParameterizedTest
    @CsvSource(
        "200, Delivered", "201, Delivered", "202, Delivered", "204, Delivered",
        "404, Gone", "410, Gone",
        "301, Rejected HTTP_301", "307, Rejected HTTP_307", "400, Rejected HTTP_400", "401, Rejected HTTP_401",
        "403, Rejected HTTP_403", "405, Rejected HTTP_405", "413, Rejected HTTP_413", "418, Rejected HTTP_418",
        "429, Retry HTTP_429 null", "500, Retry HTTP_500 null", "503, Retry HTTP_503 null",
    )
    fun `each status has one meaning`(status: Int, expected: String) {
        server.answer = { it.answer(status, headers = arrayOf("Location" to "${server.origin}/elsewhere")) }
        assertEquals(expected, send())
        assertEquals(1, server.received.size, "다른 주소로 따라가지 않는다")
    }

    @ParameterizedTest
    @CsvSource(
        "120, PT2M", "0, PT0S", "999999999, PT277777H46M39S", "-1, null", "9999999999, null", "1.5, null",
        "'Wed, 23 Dec 2026 07:28:00 GMT', null",
    )
    fun `only seconds of retry-after are followed`(value: String, expected: String) {
        server.answer = { it.answer(429, headers = arrayOf("Retry-After" to value)) }
        assertEquals("Retry HTTP_429 $expected", send())
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{"reason":"BadJwtToken"}|HTTP_403_BadJwtToken""",
            """{"reason":"BadJwtToken https://web.push.apple.com/secret"}|HTTP_403""",
            """{"reason":12}|HTTP_403""",
            """{"message":"BadJwtToken"}|HTTP_403""",
            """["reason"]|HTTP_403""",
            """not json|HTTP_403""",
        ],
    )
    fun `only a plain reason of the error body is kept`(body: String, code: String) {
        server.answer = { it.answer(403, body) }
        assertEquals("Rejected $code", send())
    }

    @Test
    fun `a huge error body is cut`() {
        server.answer = { it.answer(403, """{"reason":"BadJwtToken","padding":"${"x".repeat(1_000_000)}"}""") }
        assertEquals("Rejected HTTP_403", send())
    }

    @Test
    fun `missing answers are retried within the time limit`() {
        val release = CountDownLatch(1)
        val hanging = mapOf<String, (HttpExchange) -> Unit>(
            "헤더가 오지 않음" to { release.await() },
            "본문에서 멈춤" to {
                it.sendResponseHeaders(201, 10)
                it.responseBody.flush()
                release.await()
            },
        )
        try {
            hanging.forEach { (name, answer) ->
                server.answer = answer
                val outcome = assertTimeoutPreemptively(Duration.ofSeconds(5)) { send(gateway(Duration.ofMillis(500))) }
                assertEquals("Retry NO_RESPONSE null", outcome, name)
            }
        } finally {
            release.countDown()
        }
        server.answer = { }
        assertEquals("Retry NO_RESPONSE null", send(), "답 없이 연결을 끊음")
        server.close()
        assertEquals("Retry CONNECT_FAILED null", send(), "연결할 수 없음")
    }

    /** 운영에서 쓰는 배선이다. DB 에 이런 주소가 들어 있어도 내부망으로 요청이 나가지 않는다. */
    @Test
    fun `production gateway sends nothing outside the push services`() {
        val gateway = webPushGateway(signer, Duration.ofSeconds(10))
        assertEquals("Rejected ENDPOINT_NOT_ALLOWED", send(gateway))
        assertEquals(0, server.received.size)
    }

    @ParameterizedTest
    @ValueSource(strings = ["곡선 밖의 키", "짧은 키", "base64 가 아닌 키"])
    fun `broken device key is not sent`(case: String) {
        val key = when (case) {
            "곡선 밖의 키" -> offCurve(device.p256dh)
            "짧은 키" -> device.auth
            else -> "="
        }
        val target = PushTarget(server.endpoint(), key, device.auth)
        assertEquals("Rejected ENCRYPTION_FAILED", gateway.send(target, message, TTL).text())
        assertEquals(0, server.received.size)
    }

    private fun gateway(requestTimeout: Duration) = WebPushGateway(signer, requestTimeout, server::owns)

    private fun send(gateway: PushGateway = this.gateway) =
        gateway.send(device.target(server.endpoint()), message, TTL).text()

    private fun PushOutcome.text() = when (this) {
        is PushOutcome.Rejected -> "Rejected $code"
        is PushOutcome.Retry -> "Retry $code $after"
        PushOutcome.Delivered -> "Delivered"
        PushOutcome.Gone -> "Gone"
    }

    private fun json(part: String) =
        Contracts.json.readTree(P256.bytes(part)).properties().associate { (name, value) -> name to value.asString() }

    private companion object {
        val TTL: Duration = Duration.ofHours(24)
        val AUTHORIZATION = Regex("vapid t=([A-Za-z0-9_.-]+), k=([A-Za-z0-9_-]+)")
    }
}
