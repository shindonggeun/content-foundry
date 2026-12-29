package foundry.domainlayer.auth.adapter.out.security

import foundry.domainlayer.auth.application.port.out.SecretCipher
import foundry.global.hash.sha256Hex
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** AES-256-GCM. 결과는 nonce, 암호문, tag 를 이어 붙인 것이다. 키의 형식은 기동할 때 확인한다. */
@Component
@Profile("api")
class AesGcmSecretCipher(@Value("\${foundry.auth.mfa.encryption-key}") encodedKey: String) : SecretCipher {
    private val random = SecureRandom()
    private val key = encodedKey.takeIf { it.isNotEmpty() }?.let { Base64.getDecoder().decode(it) }
        ?.also { require(it.size == KEY_BYTES) { "암호화 키는 ${KEY_BYTES}바이트여야 합니다" } }

    /** 키의 지문. 키를 바꾸면 이전 키로 암호화한 행을 구분할 수 있다. */
    override val keyId: String? = key?.let { sha256Hex("mfa-key-v1".toByteArray() + it).take(16) }

    override fun seal(plain: ByteArray, aad: String): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce, aad).doFinal(plain)
    }

    override fun open(keyId: String, sealed: ByteArray, aad: String): ByteArray {
        check(keyId == this.keyId) { "이 비밀값을 암호화한 키가 설정되지 않았습니다" }
        return cipher(Cipher.DECRYPT_MODE, sealed.copyOf(NONCE_BYTES), aad)
            .doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES)
    }

    private fun cipher(mode: Int, nonce: ByteArray, aad: String): Cipher {
        val key = checkNotNull(key) { "암호화 키가 설정되지 않았습니다" }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(aad.toByteArray())
        }
    }

    private companion object {
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}
