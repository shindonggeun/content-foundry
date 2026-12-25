package foundry.application.auth

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 요청을 보낸 사용자. 요청마다 DB 에서 다시 읽으므로 권한을 회수하면 다음 요청부터 막힌다. */
data class Actor(val userId: UUID, val loginId: String, val admin: Boolean)

class User(
    val id: UUID,
    val loginId: String,
    val passwordHash: String,
    val admin: Boolean,
    val enabled: Boolean,
)

class ActiveSession(val actor: Actor, val expiresAt: Instant)

interface UserStore {
    fun findByLoginId(loginId: String): User?

    /** 이미 있는 로그인 ID 면 아무것도 바꾸지 않고 false. */
    fun insertAdmin(loginId: String, passwordHash: String): Boolean
}

/** 토큰 원문은 받지 않는다. 만료 시각은 DB 시각으로 정하고 판정한다. */
interface SessionStore {
    fun create(userId: UUID, tokenHash: String, ttl: Duration): Instant

    /** 만료되거나 폐기된 세션, 비활성 사용자의 세션은 null. */
    fun findActive(tokenHash: String): ActiveSession?

    fun revoke(tokenHash: String)
}

interface PasswordHasher {
    fun hash(password: String): String

    fun matches(password: String, hash: String): Boolean
}
