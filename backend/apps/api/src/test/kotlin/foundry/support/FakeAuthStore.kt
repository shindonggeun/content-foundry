package foundry.support

import foundry.application.auth.ActiveSession
import foundry.application.auth.Actor
import foundry.application.auth.PasswordHasher
import foundry.application.auth.SessionStore
import foundry.application.auth.User
import foundry.application.auth.UserStore
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 메모리 사용자와 세션. 만료 판정은 DB 가 하므로 PostgreSQL 테스트에서만 확인한다. */
@Primary
class FakeAuthStore : UserStore, SessionStore {
    private val users = ConcurrentHashMap<String, User>()
    private val sessions = ConcurrentHashMap<String, ActiveSession>()

    /** 저장된 토큰 해시. */
    val tokenHashes: Set<String> get() = sessions.keys

    /** true 면 세션 조회가 DB 장애처럼 실패한다. */
    @Volatile
    var unavailable = false

    fun addUser(passwords: PasswordHasher, admin: Boolean = false, enabled: Boolean = true): TestUser {
        val user = TestUser.random()
        users[user.loginId] = User(user.id, user.loginId, passwords.hash(user.password), admin, enabled)
        return user
    }

    override fun findByLoginId(loginId: String): User? = users[loginId]

    override fun insertAdmin(loginId: String, passwordHash: String): Boolean =
        users.putIfAbsent(loginId, User(UUID.randomUUID(), loginId, passwordHash, admin = true, enabled = true)) == null

    override fun create(userId: UUID, tokenHash: String, ttl: Duration): Instant {
        val user = users.values.single { it.id == userId }
        val expiresAt = Instant.parse("2026-12-25T00:00:00Z").plus(ttl)
        sessions[tokenHash] = ActiveSession(Actor(user.id, user.loginId, user.admin), expiresAt)
        return expiresAt
    }

    override fun findActive(tokenHash: String): ActiveSession? {
        if (unavailable) throw DataAccessResourceFailureException("테스트 장애")
        return sessions[tokenHash]
    }

    override fun revoke(tokenHash: String) {
        sessions.remove(tokenHash)
    }
}
