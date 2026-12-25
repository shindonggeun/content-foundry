package foundry.application.auth

import foundry.application.stableHash
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** 확인된 로그인. CSRF 토큰이 문자열로 새지 않도록 data class 로 두지 않는다. */
class Session(val actor: Actor, val tokenHash: String, val csrfToken: String, val expiresAt: Instant)

/** [token] 은 쿠키로만 내보내고 저장하지 않는다. */
class OpenedSession(val token: String, val session: Session)

/** 없는 사용자, 틀린 비밀번호, 비활성 사용자를 구분하지 않는다. */
class LoginFailedException : RuntimeException("로그인하지 못했습니다")

class AuthService(
    private val users: UserStore,
    private val sessions: SessionStore,
    private val passwords: PasswordHasher,
    private val sessionTtl: Duration,
) {
    private val random = SecureRandom()

    /** 없는 사용자도 같은 비용으로 비교해 응답 시간으로 구분하지 못하게 한다. */
    private val unknownUserHash = passwords.hash(newToken())

    fun login(loginId: String, password: String): OpenedSession {
        val user = users.findByLoginId(loginId.lowercase())
        val matched = passwords.matches(password, user?.passwordHash ?: unknownUserHash)
        if (user == null || !matched || !user.enabled) throw LoginFailedException()
        val token = newToken()
        val expiresAt = sessions.create(user.id, tokenHash(token), sessionTtl)
        return OpenedSession(token, session(token, Actor(user.id, user.loginId, user.admin), expiresAt))
    }

    fun logout(session: Session) = sessions.revoke(session.tokenHash)

    fun findSession(token: String): Session? =
        sessions.findActive(tokenHash(token))?.let { session(token, it.actor, it.expiresAt) }

    /** 이미 있는 로그인 ID 면 비밀번호도 권한도 바꾸지 않고 false. */
    fun registerAdmin(loginId: String, password: String): Boolean =
        users.insertAdmin(loginId.lowercase(), passwords.hash(password))

    /** 접두어가 달라 DB 의 해시를 읽어도 CSRF 토큰을 알 수 없다. 같은 세션의 CSRF 토큰은 늘 같다. */
    private fun session(token: String, actor: Actor, expiresAt: Instant) =
        Session(actor, tokenHash(token), stableHash("csrf-v1", token), expiresAt)

    private fun tokenHash(token: String) = stableHash("session-v1", token)

    private fun newToken(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
}
