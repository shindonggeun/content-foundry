package foundry

import foundry.adapter.security.AesGcmSecretCipher
import foundry.application.auth.Totp
import foundry.application.auth.base32
import foundry.support.decodeBase32
import foundry.support.randomMfaKey
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Instant
import javax.crypto.AEADBadTagException

class TotpTest {
    /** RFC 6238 부록 B 의 시험용 비밀값. */
    private val secret = "12345678901234567890".toByteArray()

    /** RFC 6238 부록 B 의 SHA1 8자리에서 뒤 6자리. */
    @ParameterizedTest
    @CsvSource(
        "59, 287082", "1111111109, 081804", "1111111111, 050471", "1234567890, 005924", "2000000000, 279037",
        "20000000000, 353130",
    )
    fun `codes match the rfc vectors`(seconds: Long, code: String) =
        assertEquals(code, Totp.code(secret, Totp.step(Instant.ofEpochSecond(seconds))))

    @Test
    fun `one step before and after is accepted but a used step is not`() {
        val now = Instant.ofEpochSecond(1_234_567_890)
        val step = Totp.step(now)
        (-1L..1L).forEach { assertEquals(step + it, Totp.matchingStep(secret, Totp.code(secret, step + it), now, after = 0)) }
        listOf(-2L, 2L).forEach { assertNull(Totp.matchingStep(secret, Totp.code(secret, step + it), now, after = 0)) }
        assertNull(Totp.matchingStep(secret, Totp.code(secret, step), now, after = step))
        assertNull(Totp.matchingStep(secret, Totp.code(secret, step - 1), now, after = step))
    }

    @Test
    fun `base32 matches the rfc and reads back`() {
        // RFC 4648 의 "fooba" 와 인증 앱 안내에 흔한 20바이트 비밀값
        assertEquals("MZXW6YTB", base32("fooba".toByteArray()))
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", base32(secret))
        assertArrayEquals(secret, decodeBase32(base32(secret)))
    }

    @Test
    fun `enrollment address escapes spaces and separators`() = assertEquals(
        "otpauth://totp/Content%20Foundry:a%40b.example?secret=ABC&issuer=Content%20Foundry" +
            "&algorithm=SHA1&digits=6&period=30",
        Totp.uri("Content Foundry", "a@b.example", "ABC"),
    )

    @Test
    fun `sealed secret opens only with the same key and owner`() {
        val cipher = AesGcmSecretCipher(randomMfaKey())
        val keyId = checkNotNull(cipher.keyId)
        val sealed = cipher.seal(secret, "user-1")
        assertEquals(48, sealed.size)
        assertNotEquals(sealed.toList(), cipher.seal(secret, "user-1").toList(), "nonce 는 매번 다르다")
        assertArrayEquals(secret, cipher.open(keyId, sealed, "user-1"))
        assertThrows(AEADBadTagException::class.java) { cipher.open(keyId, sealed, "user-2") }

        val other = AesGcmSecretCipher(randomMfaKey())
        assertNotEquals(keyId, other.keyId)
        assertThrows(IllegalStateException::class.java) { other.open(keyId, sealed, "user-1") }
        val missing = AesGcmSecretCipher("")
        assertNull(missing.keyId)
        assertThrows(IllegalStateException::class.java) { missing.open(keyId, sealed, "user-1") }
    }
}
