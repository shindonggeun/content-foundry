package foundry.support

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import foundry.domainlayer.notification.adapter.out.push.P256
import foundry.domainlayer.notification.application.port.out.ClaimedDelivery
import foundry.domainlayer.notification.application.port.out.NewSubscription
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.application.port.out.PushTarget
import foundry.domainlayer.notification.application.port.out.SubscriptionOwner
import foundry.domainlayer.notification.application.port.out.SubscriptionView
import foundry.domainlayer.notification.domain.model.DeliveryStatus
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.QuietHours
import tools.jackson.databind.JsonNode
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 실행할 때마다 새로 만드는 서버 키. */
class TestVapid {
    private val pair = P256.generate()
    val publicKey: String = P256.text(P256.raw(pair.public as ECPublicKey))
    val privateKey: String = P256.text(
        (pair.private as ECPrivateKey).s.toByteArray().let { ByteArray(maxOf(32 - it.size, 0)) + it.takeLast(32) },
    )
    val subject = "mailto:ops@example.invalid"
    val settings = listOf(
        "PUSH_VAPID_PUBLIC_KEY=$publicKey", "PUSH_VAPID_PRIVATE_KEY=$privateKey", "PUSH_VAPID_SUBJECT=$subject",
    )
}

/** 형식은 맞지만 곡선 밖에 있는 공개 키. */
fun offCurve(publicKey: String): String =
    P256.text(P256.bytes(publicKey).also { it[64] = (it[64].toInt() xor 1).toByte() })

/** 구독한 브라우저. 받은 본문을 자기 키로 푼다. */
class TestDevice(private val private: ECPrivateKey, private val public: ByteArray, private val secret: ByteArray) {
    val p256dh: String = P256.text(public)
    val auth: String = P256.text(secret)

    fun target(endpoint: String) = PushTarget(endpoint, p256dh, auth)

    /** RFC 8291 의 받는 쪽. 서버 코드의 계산을 쓰지 않는다. */
    fun decrypt(body: ByteArray): ByteArray {
        val salt = body.copyOf(16)
        val content = 21 + body[20]
        val sender = body.copyOfRange(21, content)
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(private)
            doPhase(P256.publicKey(sender), true)
            generateSecret()
        }
        val one = byteArrayOf(1)
        val input = hmac(hmac(secret, shared), "WebPush: info\u0000".toByteArray() + public + sender + one)
        val key = hmac(salt, input)
        val cek = hmac(key, "Content-Encoding: aes128gcm\u0000".toByteArray() + one).copyOf(16)
        val nonce = hmac(key, "Content-Encoding: nonce\u0000".toByteArray() + one).copyOf(12)
        val padded = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
            doFinal(body, content, body.size - content)
        }
        check(padded.last() == 2.toByte()) { "마지막 레코드가 아닙니다" }
        return padded.copyOf(padded.size - 1)
    }

    private fun hmac(key: ByteArray, data: ByteArray) =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    companion object {
        fun random(): TestDevice {
            val pair = P256.generate()
            val secret = ByteArray(16).also(SecureRandom()::nextBytes)
            return TestDevice(pair.private as ECPrivateKey, P256.raw(pair.public as ECPublicKey), secret)
        }
    }
}

/** 127.0.0.1 에만 여는 가짜 푸시 서비스. 받은 요청을 모두 기록하고 [answer] 로 답한다. */
class FakePushServer : AutoCloseable {
    class Received(val path: String, private val headers: Map<String, List<String>>, val body: ByteArray) {
        /** JDK 서버는 이름의 첫 글자만 대문자로 바꿔 둔다. */
        fun header(name: String): String? =
            headers.entries.singleOrNull { it.key.equals(name, ignoreCase = true) }?.value?.single()
    }

    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val received = CopyOnWriteArrayList<Received>()

    @Volatile
    var answer: (HttpExchange) -> Unit = { it.answer(201) }

    val origin = "http://127.0.0.1:${server.address.port}"

    /** 구독 주소처럼 추측할 수 없는 경로를 붙인다. */
    fun endpoint(): String = "$origin/send/${UUID.randomUUID()}"

    /** 게이트웨이에 이 서버만 허용한다. */
    fun owns(endpoint: URI) = endpoint.toString().startsWith("$origin/")

    init {
        server.executor = executor
        server.createContext("/") { exchange ->
            exchange.use {
                received += Received(it.requestURI.path, it.requestHeaders.toMap(), it.requestBody.readAllBytes())
                answer(it)
            }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}

fun HttpExchange.answer(status: Int, body: String = "", vararg headers: Pair<String, String>) {
    headers.forEach { (name, value) -> responseHeaders.add(name, value) }
    val bytes = body.toByteArray()
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) responseBody.write(bytes)
}

fun FakePushServer.Received.message(device: TestDevice): JsonNode = Contracts.json.readTree(device.decrypt(body))

/**
 * 한 기기로 가는 전송 하나를 메모리에 둔다. 실제 DB 는 http 주소를 받지 않아 가짜 서버로 보내는 테스트가 쓴다.
 * 잡고 적는 규칙은 `JdbcPushStore` 와 같다.
 */
class MemoryPushStore(
    private val target: PushTarget,
    private val vapidKeyId: String,
    private val kind: NotificationKind = NotificationKind.FIRST_REVIEW_READY,
    private val quietHours: QuietHours? = null,
) : PushStore {
    val notificationId: UUID = UUID.randomUUID()
    val subscriptionId: UUID = UUID.randomUUID()
    var now: Instant = Instant.parse("2026-12-27T00:00:00Z")
    val expiresAt: Instant = now.plus(Duration.ofHours(24))
    var subscribed = true
    var status = DeliveryStatus.PENDING
    var attempt = 0
    var availableAt = now
    var lastError: String? = null
    private var token: UUID? = null
    private var claimUntil: Instant? = null

    override fun claimNext(token: UUID, ttl: Duration): ClaimedDelivery? {
        val claimed = claimUntil?.let { it >= now } ?: false
        if (!subscribed || status != DeliveryStatus.PENDING || availableAt > now || claimed) return null
        this.token = token
        claimUntil = now.plus(ttl)
        return ClaimedDelivery(
            notificationId, subscriptionId, token, ++attempt, now, expiresAt, kind, target, vapidKeyId,
            userEnabled = true, permitted = true, muted = false, quietHours,
        )
    }

    override fun markSent(claim: ClaimedDelivery) = update(claim) {
        status = DeliveryStatus.SENT
        lastError = null
    }

    override fun finish(claim: ClaimedDelivery, status: DeliveryStatus, error: String) = update(claim) {
        this.status = status
        lastError = error
    }

    override fun retryLater(claim: ClaimedDelivery, delay: Duration, error: String) = update(claim) {
        availableAt = now.plus(delay)
        lastError = error
    }

    override fun deferUntil(claim: ClaimedDelivery, until: Instant) = update(claim) {
        availableAt = until
        attempt--
    }

    override fun delete(id: UUID): Boolean = (subscribed && id == subscriptionId).also { if (it) subscribed = false }

    private fun update(claim: ClaimedDelivery, change: () -> Unit): Boolean {
        if (status != DeliveryStatus.PENDING || token != claim.token) return false
        change()
        token = null
        claimUntil = null
        return true
    }

    override fun lockUser(userId: UUID): Unit = unused()
    override fun findByEndpointForUpdate(endpointHash: String): SubscriptionOwner = unused()
    override fun countByUser(userId: UUID): Int = unused()
    override fun insert(id: UUID, userId: UUID, subscription: NewSubscription): Boolean = unused()
    override fun refresh(id: UUID, subscription: NewSubscription): Unit = unused()
    override fun deleteOwned(userId: UUID, id: UUID): Boolean = unused()
    override fun listByUser(userId: UUID): List<SubscriptionView> = unused()
    override fun fanOut(notificationId: UUID, ttl: Duration): Unit = unused()

    private fun unused(): Nothing = error("전송은 이 메서드를 쓰지 않습니다")
}
