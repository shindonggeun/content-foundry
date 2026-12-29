package foundry.domainlayer.notification.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.TestDevice
import foundry.support.TestSession
import foundry.support.TestVapid
import foundry.support.assertError
import foundry.support.offCurve
import foundry.support.request
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.http.HttpResponse
import java.util.UUID

private const val PATH = "/api/v1/push-subscriptions"

/** P3-11: DB 에 닿기 전에 거절하는 요청. 저장은 `NotificationApiPostgresTest` 가 본다. */
@ApiServerTest
class PushSubscriptionApiTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    private val device = TestDevice.random()
    private lateinit var session: TestSession

    @BeforeEach
    fun login() {
        store.clearAttempts()
        session = store.addUser(passwords).openSession(port)
    }

    @ParameterizedTest
    @CsvSource(
        "endpoint, http://fcm.googleapis.com/x",
        "endpoint, https://fcm.googleapis.com/한글",
        "endpoint, ''",
        "p256dh, short",
        "auth, short",
        "auth, '======================'",
        "applicationServerKey, short",
    )
    fun `malformed values are rejected by name`(name: String, value: String) =
        assertError(400, "VALIDATION_FAILED", register(name to value), "/$name")

    @Test
    fun `body is closed and every field is required`() {
        assertError(400, "VALIDATION_FAILED", register("expirationTime" to "0"), "/expirationTime")
        val missing = request(port, "PUT", PATH, *session.headers, body = "{}")
        assertError(400, "VALIDATION_FAILED", missing, "/endpoint", "/p256dh", "/auth", "/applicationServerKey")
        val long = register("endpoint" to "https://fcm.googleapis.com/${"a".repeat(2048)}")
        assertError(400, "VALIDATION_FAILED", long, "/endpoint")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "https://127.0.0.1/x", "https://169.254.169.254/latest", "https://localhost/x", "https://evil.example/x",
            "https://fcm.googleapis.com:8443/x", "https://fcm.googleapis.com@evil.example/x",
        ],
    )
    fun `only known push services can be registered`(endpoint: String) =
        assertError(422, "UNPROCESSABLE_REQUEST", register("endpoint" to endpoint), "/endpoint")

    @Test
    fun `keys that cannot work are rejected together`() {
        val response = register(
            "endpoint" to "https://push.example/x",
            "p256dh" to offCurve(device.p256dh),
            "applicationServerKey" to TestVapid().publicKey,
        )
        assertError(422, "UNPROCESSABLE_REQUEST", response, "/endpoint", "/p256dh", "/applicationServerKey")
    }

    @Test
    fun `session and csrf token are required`() {
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", PATH))
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "PUT", PATH, body = body()))
        val withoutToken = arrayOf("Cookie", session.cookie)
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "PUT", PATH, *withoutToken, body = body()))
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "DELETE", "$PATH/${UUID.randomUUID()}", *withoutToken))
    }

    private fun register(vararg changes: Pair<String, String>): HttpResponse<String> =
        request(port, "PUT", PATH, *session.headers, body = body(*changes))

    private fun body(vararg changes: Pair<String, String>): String = Contracts.json.writeValueAsString(
        mapOf(
            "endpoint" to "https://fcm.googleapis.com/fcm/send/${UUID.randomUUID()}",
            "p256dh" to device.p256dh,
            "auth" to device.auth,
            "applicationServerKey" to vapid.publicKey,
        ) + changes,
    )

    companion object {
        private val vapid = TestVapid()

        @JvmStatic
        @DynamicPropertySource
        fun push(registry: DynamicPropertyRegistry) = registry.add("PUSH_VAPID_PUBLIC_KEY") { vapid.publicKey }
    }
}
