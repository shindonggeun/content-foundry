package foundry.domainlayer.connection.adapter.out.security

import foundry.domainlayer.connection.application.port.out.TokenCipher
import foundry.domainlayer.connection.domain.model.SealedSecret
import foundry.global.hash.sha256Hex
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 32바이트 키의 지문. 저장한 값이 어느 키로 암호화됐는지 구분하는 데만 쓴다. */
internal fun tokenKeyId(key: ByteArray): String = sha256Hex("youtube-token-key-v1".toByteArray() + key).take(16)

/** AES-256-GCM. 결과는 nonce, 암호문, tag 를 이어 붙인 것이다. [current] 가 없으면 암호화하지 못하고, [previous] 는 읽는 데만 쓴다. */
class AesGcmTokenCipher(current: ByteArray?, previous: List<ByteArray>) : TokenCipher {
    private val random = SecureRandom()
    private val keys = (listOfNotNull(current) + previous).associateBy(::tokenKeyId)
    private val currentId = current?.let(::tokenKeyId)

    override fun seal(plain: String, context: String): SealedSecret {
        val keyId = checkNotNull(currentId) { "토큰을 암호화할 키가 설정되지 않았습니다" }
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val sealed = cipher(Cipher.ENCRYPT_MODE, keys.getValue(keyId), nonce, context).doFinal(plain.toByteArray())
        return SealedSecret(keyId, nonce + sealed)
    }

    override fun open(sealed: SealedSecret, context: String): String? {
        val key = keys[sealed.keyId] ?: return null
        return try {
            cipher(Cipher.DECRYPT_MODE, key, sealed.bytes.copyOf(NONCE_BYTES), context)
                .doFinal(sealed.bytes, NONCE_BYTES, sealed.bytes.size - NONCE_BYTES).decodeToString()
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    override fun isCurrent(sealed: SealedSecret): Boolean = sealed.keyId == currentId

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, context: String): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(context.toByteArray())
        }

    private companion object {
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}
