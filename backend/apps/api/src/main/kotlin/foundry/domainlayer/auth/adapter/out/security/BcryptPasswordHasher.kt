package foundry.domainlayer.auth.adapter.out.security

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import org.springframework.context.annotation.Profile
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Component

/** `{bcrypt}…` 로 저장한다. 다른 접두어나 깨진 해시는 틀린 비밀번호로 본다. */
@Component
@Profile("api")
class BcryptPasswordHasher : PasswordHasher {
    private val bcrypt = BCryptPasswordEncoder()

    override fun hash(password: String): String = "{bcrypt}" + requireNotNull(bcrypt.encode(password))

    override fun matches(password: String, hash: String): Boolean {
        val encoded = STORED.matchEntire(hash)?.groupValues?.get(1) ?: return false
        return bcrypt.matches(password, encoded)
    }

    private companion object {
        /** V2 의 users_password_hash_bcrypt 와 같다. */
        val STORED = Regex("""\{bcrypt\}(\$2[aby]\$(?:0[4-9]|[12][0-9]|3[01])\$[./A-Za-z0-9]{53})""")
    }
}
