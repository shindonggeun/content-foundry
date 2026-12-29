package foundry.domainlayer.auth.domain.model

import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 6238 TOTP. 인증 앱의 기본값인 SHA1, 30초, 6자리만 쓴다. */
internal object Totp {
    const val SECRET_BYTES = 20
    private const val PERIOD_SECONDS = 30L

    fun step(now: Instant): Long = Math.floorDiv(now.epochSecond, PERIOD_SECONDS)

    fun code(secret: ByteArray, step: Long): String {
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret, "HmacSHA1")) }
        val hash = mac.doFinal(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(step).array())
        val offset = hash.last().toInt() and 0x0f
        val number = ByteBuffer.wrap(hash, offset, Int.SIZE_BYTES).int and Int.MAX_VALUE
        return (number % 1_000_000).toString().padStart(6, '0')
    }

    /** 앞뒤 한 단계까지 받는다. [after] 이하의 단계는 이미 쓴 것이라 받지 않는다. 맞는 단계가 없으면 null. */
    fun matchingStep(secret: ByteArray, code: String, now: Instant, after: Long): Long? {
        val current = step(now)
        return (current - 1..current + 1)
            .filter { MessageDigest.isEqual(code(secret, it).toByteArray(), code.toByteArray()) }
            .firstOrNull { it > after }
    }

    /** 인증 앱이 QR 로 읽는 주소. */
    fun uri(issuer: String, account: String, secret: String): String =
        "otpauth://totp/${encode(issuer)}:${encode(account)}?secret=$secret&issuer=${encode(issuer)}" +
            "&algorithm=SHA1&digits=6&period=$PERIOD_SECONDS"

    /** 인증 앱은 `+` 를 공백으로 읽지 않는다. */
    private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")
}

private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

/** RFC 4648 Base32. 5바이트 단위로만 쓰므로 `=` 를 채우지 않는다. */
internal fun base32(bytes: ByteArray): String {
    require(bytes.size % 5 == 0) { "5바이트 단위여야 합니다" }
    val bits = bytes.joinToString("") { (it.toInt() and 0xff).toString(2).padStart(8, '0') }
    return bits.chunked(5).joinToString("") { BASE32[it.toInt(2)].toString() }
}
