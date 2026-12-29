package foundry.domainlayer.notification.adapter.out.push

import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val SALT_BYTES = 16
private const val RECORD_SIZE = 4096
private const val TAG_BITS = 128

/** 뒤에 레코드가 더 없다는 표시(RFC 8188). */
private const val LAST_RECORD: Byte = 2

/** 기기만 풀 수 있는 본문을 만든다(RFC 8291, `aes128gcm` 레코드 하나). 푸시 서비스는 내용을 볼 수 없다. */
internal object WebPushEncryption {
    private val random = SecureRandom()

    /**
     * [p256dh] 와 [auth] 는 브라우저 구독의 base64url 값이다. 메시지마다 새 키와 salt 를 쓴다.
     * @throws IllegalArgumentException 구독의 키가 잘못됐다
     */
    fun encrypt(plaintext: ByteArray, p256dh: String, auth: String): ByteArray {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        return encrypt(plaintext, P256.bytes(p256dh), P256.bytes(auth), P256.generate(), salt)
    }

    fun encrypt(plaintext: ByteArray, device: ByteArray, auth: ByteArray, sender: KeyPair, salt: ByteArray): ByteArray {
        val senderPublic = P256.raw(sender.public as ECPublicKey)
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(sender.private)
            doPhase(P256.publicKey(device), true)
            generateSecret()
        }
        // JDK 21 에는 HKDF 공개 API 가 없다. 필요한 길이가 모두 32바이트 이하라 HMAC 두 번이면 된다
        val input = hkdf(auth, shared, "WebPush: info\u0000".toByteArray() + device + senderPublic, 32)
        val key = hkdf(salt, input, "Content-Encoding: aes128gcm\u0000".toByteArray(), 16)
        val nonce = hkdf(salt, input, "Content-Encoding: nonce\u0000".toByteArray(), 12)
        val header = ByteBuffer.allocate(SALT_BYTES + Int.SIZE_BYTES + 1 + senderPublic.size)
            .put(salt).putInt(RECORD_SIZE).put(senderPublic.size.toByte()).put(senderPublic).array()
        val sealed = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            doFinal(plaintext + LAST_RECORD)
        }
        return header + sealed
    }

    private fun hkdf(salt: ByteArray, secret: ByteArray, info: ByteArray, length: Int): ByteArray =
        hmac(hmac(salt, secret), info + 1).copyOf(length)

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
}
