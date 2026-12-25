package foundry

import foundry.adapter.security.BcryptPasswordHasher
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BcryptPasswordHasherTest {
    private val passwords = BcryptPasswordHasher()

    @Test
    fun `only the right password matches`() {
        val hash = passwords.hash("right")
        assertTrue(hash.startsWith("{bcrypt}$"))
        assertTrue(passwords.matches("right", hash))
        assertFalse(passwords.matches("wrong", hash))
    }

    /** 예외가 나면 로그인이 401 이 아니라 500 이 된다. */
    @Test
    fun `other prefixes and broken hashes are a mismatch, not an error`() {
        val hash = passwords.hash("right")
        listOf(
            "", "right", "{noop}right", "{bcrypt}", "{bcrypt}right",
            hash.removePrefix("{bcrypt}"), hash.replace("{bcrypt}", "{noop}"), hash.dropLast(1), hash + "x",
            // BCrypt 의 비용은 4~31 이다
            hash.replace("$10$", "$03$"), hash.replace("$10$", "$99$"),
        ).forEach { assertFalse(passwords.matches("right", it), it) }
    }
}
