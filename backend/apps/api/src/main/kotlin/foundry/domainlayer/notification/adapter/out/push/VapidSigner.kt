package foundry.domainlayer.notification.adapter.out.push

import foundry.domainlayer.notification.application.port.out.PushKeys
import foundry.global.hash.sha256Hex
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.time.Duration
import java.time.Instant

private val PUBLIC_KEY = Regex("[A-Za-z0-9_-]{87}")
private val PRIVATE_KEY = Regex("[A-Za-z0-9_-]{43}")
private val SUBJECT = Regex("(mailto:|https://)[!-~]+")

/** JDK 의 기본 ECDSA 는 DER 로 서명한다. JWT 는 64바이트 고정 길이만 받는다. */
private const val ES256 = "SHA256withECDSAinP1363Format"

/** 받은 문자열 대신 다시 적은 값을 쓴다. 같은 키를 다르게 적은 값이 다른 키로 보이지 않게 한다. */
private fun readPublicKey(text: String): ByteArray {
    val key = try {
        PUBLIC_KEY.matchEntire(text)?.let { P256.publicKey(P256.bytes(it.value)) }
    } catch (_: IllegalArgumentException) {
        null
    }
    return P256.raw(requireNotNull(key) { "PUSH_VAPID_PUBLIC_KEY 는 P-256 공개 키 65바이트를 base64url 로 적은 87자여야 합니다" })
}

/** 구독에 함께 저장해, 키를 바꾼 뒤 옛 키로 만든 구독을 가려낸다. */
private fun fingerprint(publicKey: ByteArray) = sha256Hex(publicKey).take(16)

/** API 가 브라우저에 알려 주는 공개 키. [text] 가 비어 있으면 푸시가 꺼진 것이다. */
internal class VapidPublicKey(text: String) : PushKeys {
    private val raw = text.takeIf { it.isNotEmpty() }?.let(::readPublicKey)

    override val serverKey: String? = raw?.let(P256::text)
    override val serverKeyId: String? = raw?.let(::fingerprint)

    override fun isUsable(p256dh: String): Boolean = try {
        P256.publicKey(P256.bytes(p256dh))
        true
    } catch (_: IllegalArgumentException) {
        false
    }
}

/**
 * 푸시 서비스에 이 서버임을 증명한다(RFC 8292). 토큰은 서비스마다 하나를 만들어 다시 쓴다. Apple 은 한 시간에 한 번보다
 * 자주 만들지 말고 만료를 24시간 안으로 두라고 요구한다. 만료 시각은 앱 서버의 시계를 따른다.
 *
 * @throws IllegalArgumentException 형식이 틀리거나 두 키가 한 쌍이 아니다. 메시지에 값을 적지 않는다
 */
internal class VapidSigner(
    publicKey: String,
    privateKey: String,
    private val subject: String,
    private val now: () -> Instant = Instant::now,
) {
    private class Token(val text: String, val createdAt: Instant)

    private val json = JsonMapper.builder().build()
    private val publicBytes = readPublicKey(publicKey)
    private val publicText = P256.text(publicBytes)
    private val private: ECPrivateKey = try {
        require(PRIVATE_KEY.matches(privateKey))
        P256.privateKey(P256.bytes(privateKey))
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("PUSH_VAPID_PRIVATE_KEY 는 P-256 개인 키 32바이트를 base64url 로 적은 43자여야 합니다")
    }
    private val tokens = object : LinkedHashMap<String, Token>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Token>) = size > MAX_TOKENS
    }

    val keyId = fingerprint(publicBytes)

    init {
        require(SUBJECT.matches(subject)) { "PUSH_VAPID_SUBJECT 는 mailto: 나 https:// 로 시작하는 공백 없는 ASCII 여야 합니다" }
        val probe = "probe".toByteArray()
        val paired = Signature.getInstance(ES256).run {
            initVerify(P256.publicKey(publicBytes))
            update(probe)
            verify(sign(probe))
        }
        require(paired) { "PUSH_VAPID_PUBLIC_KEY 와 PUSH_VAPID_PRIVATE_KEY 가 한 쌍이 아닙니다" }
    }

    /** [endpoint] 로 보낼 `Authorization` 헤더. */
    @Synchronized
    fun authorization(endpoint: URI): String {
        val audience = "${endpoint.scheme}://${endpoint.rawAuthority}"
        val at = now()
        val token = tokens[audience]?.takeIf { at < it.createdAt.plus(REUSE) }
            ?: Token(sign(audience, at), at).also {
                // 새로 넣어야 가장 오래된 것부터 빠진다
                tokens.remove(audience)
                tokens[audience] = it
            }
        return "vapid t=${token.text}, k=$publicText"
    }

    private fun sign(audience: String, at: Instant): String {
        val claims = mapOf("aud" to audience, "exp" to at.plus(LIFETIME).epochSecond, "sub" to subject)
        val signed = listOf(mapOf("typ" to "JWT", "alg" to "ES256"), claims)
            .joinToString(".") { P256.text(json.writeValueAsBytes(it)) }
        return "$signed.${P256.text(sign(signed.toByteArray()))}"
    }

    private fun sign(data: ByteArray): ByteArray = Signature.getInstance(ES256).run {
        initSign(private)
        update(data)
        sign()
    }

    private companion object {
        val LIFETIME: Duration = Duration.ofHours(12)
        val REUSE: Duration = Duration.ofHours(6)
        const val MAX_TOKENS = 64
    }
}
