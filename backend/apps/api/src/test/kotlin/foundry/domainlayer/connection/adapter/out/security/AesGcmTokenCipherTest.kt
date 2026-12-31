package foundry.domainlayer.connection.adapter.out.security

import foundry.domainlayer.connection.domain.model.SealedSecret
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.security.SecureRandom

class AesGcmTokenCipherTest {
    private val key = randomKey()
    private val cipher = AesGcmTokenCipher(key, previous = emptyList())

    @Test
    fun `sealed text opens only in its own context`() {
        val sealed = cipher.seal(SECRET, "youtube|refresh|a|1")
        assertEquals(SECRET, cipher.open(sealed, "youtube|refresh|a|1"))
        assertNull(cipher.open(sealed, "youtube|refresh|b|1"))
        val changed = sealed.bytes.clone().also { it[it.size - 1] = (it.last() + 1).toByte() }
        assertNull(cipher.open(SealedSecret(sealed.keyId, changed), "youtube|refresh|a|1"))
    }

    @Test
    fun `same text is sealed differently and never shows`() {
        val sealed = List(2) { cipher.seal(SECRET, "context") }
        assertFalse(sealed[0].bytes.contentEquals(sealed[1].bytes))
        sealed.forEach {
            assertFalse(SECRET in String(it.bytes, Charsets.ISO_8859_1))
            assertFalse(SECRET in "$it")
        }
    }

    @Test
    fun `previous key only opens what it sealed`() {
        val old = cipher.seal(SECRET, "context")
        val next = randomKey()
        val rotated = AesGcmTokenCipher(next, previous = listOf(key))
        assertEquals(SECRET, rotated.open(old, "context"))
        assertEquals(tokenKeyId(next), rotated.seal(SECRET, "context").keyId)
        // 앞의 키를 설정에서 뺐거나, 지문만 맞고 다른 키로 암호화한 값이다
        assertNull(AesGcmTokenCipher(next, previous = emptyList()).open(old, "context"))
        assertNull(rotated.open(SealedSecret(tokenKeyId(next), old.bytes), "context"))
    }

    @Test
    fun `without a key nothing is sealed or opened`() {
        val off = AesGcmTokenCipher(current = null, previous = emptyList())
        assertThrows(IllegalStateException::class.java) { off.seal(SECRET, "context") }
        assertNull(off.open(cipher.seal(SECRET, "context"), "context"))
    }

    private fun randomKey() = ByteArray(32).also(SecureRandom()::nextBytes)

    private companion object {
        const val SECRET = "refresh-canary"
    }
}
