package foundry.support

import foundry.domainlayer.auth.application.port.out.ActiveSession
import foundry.domainlayer.auth.application.port.out.ClientInfo
import foundry.domainlayer.auth.application.port.out.DeviceSession
import foundry.domainlayer.auth.application.port.out.LockedMfa
import foundry.domainlayer.auth.application.port.out.MfaRecord
import foundry.domainlayer.auth.application.port.out.MfaStore
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.application.port.out.SessionStore
import foundry.domainlayer.auth.application.port.out.ThrottleScope
import foundry.domainlayer.auth.application.port.out.ThrottleStore
import foundry.domainlayer.auth.application.port.out.User
import foundry.domainlayer.auth.application.port.out.UserStore
import foundry.domainlayer.auth.domain.model.Actor
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 메모리 사용자, 세션, 2단계 인증, 시도 제한. 조건부 연산은 하나씩 원자적이지만 잠금과 롤백은 흉내 내지 않는다.
 * 만료 판정은 DB 가 하므로 PostgreSQL 테스트에서만 확인한다.
 */
@Primary
class FakeAuthStore : UserStore, SessionStore, MfaStore, ThrottleStore {
    private class StoredSession(
        val id: UUID,
        val user: User,
        val createdAt: Instant,
        val expiresAt: Instant,
        val client: ClientInfo,
        val verifiedAt: Instant? = null,
    ) {
        fun verifiedAt(at: Instant?) = StoredSession(id, user, createdAt, expiresAt, client, at)
    }

    private class StoredMfa(
        val keyId: String,
        val sealedSecret: ByteArray,
        val updatedAt: Instant,
        val enabled: Boolean = false,
        val lastUsedStep: Long = 0,
    )

    private class Attempts(val failures: Int, val blockedUntil: Instant, val windowStartedAt: Instant)

    private val users = ConcurrentHashMap<String, User>()
    private val sessions = ConcurrentHashMap<String, StoredSession>()
    private val mfa = ConcurrentHashMap<UUID, StoredMfa>()
    private val recoveryCodes = ConcurrentHashMap<UUID, Set<String>>()
    private val attempts = ConcurrentHashMap<Pair<ThrottleScope, String>, Attempts>()

    /** DB 시각을 대신한다. 테스트가 앞으로만 옮긴다. */
    @Volatile
    var now: Instant = Instant.parse("2026-12-25T00:00:00Z")

    /** 저장된 토큰 해시. */
    val tokenHashes: Set<String> get() = sessions.keys

    /** true 면 세션 조회가 DB 장애처럼 실패한다. */
    @Volatile
    var unavailable = false

    fun addUser(passwords: PasswordHasher, admin: Boolean = false, enabled: Boolean = true): TestUser {
        val user = TestUser.random()
        users[user.loginId] = User(user.id, user.loginId, passwords.fastHash(user.password), admin, enabled)
        return user
    }

    /** 같은 주소를 쓰는 다른 테스트의 실패가 이어지지 않게 한다. */
    fun clearAttempts() = attempts.clear()

    override fun findByLoginId(loginId: String): User? = users[loginId]

    override fun insertAdmin(loginId: String, passwordHash: String): Boolean =
        users.putIfAbsent(loginId, User(UUID.randomUUID(), loginId, passwordHash, admin = true, enabled = true)) == null

    override fun lockWithPassword(user: User): Boolean = users[user.loginId]?.let {
        it.id == user.id && it.enabled && it.passwordHash == user.passwordHash
    } == true

    override fun updatePassword(userId: UUID, passwordHash: String) {
        val user = users.values.single { it.id == userId }
        users[user.loginId] = User(user.id, user.loginId, passwordHash, user.admin, user.enabled)
    }

    override fun create(userId: UUID, tokenHash: String, ttl: Duration, client: ClientInfo) {
        val user = users.values.single { it.id == userId }
        sessions[tokenHash] = StoredSession(UUID.randomUUID(), user, now, now.plus(ttl), client)
    }

    override fun findActive(tokenHash: String): ActiveSession? {
        if (unavailable) throw DataAccessResourceFailureException("테스트 장애")
        return sessions[tokenHash]?.run {
            val enrolled = mfa[user.id]?.enabled == true
            ActiveSession(id, Actor(user.id, user.loginId, user.admin), expiresAt, enrolled, verifiedAt)
        }
    }

    override fun listActive(userId: UUID): List<DeviceSession> = sessions.values
        .filter { it.user.id == userId }
        .sortedByDescending { it.createdAt }
        .map {
            DeviceSession(
                it.id, it.createdAt, it.expiresAt, it.verifiedAt != null, it.client.userAgent, it.client.address,
            )
        }

    override fun revokeById(userId: UUID, sessionId: UUID): Boolean =
        sessions.values.removeIf { it.id == sessionId && it.user.id == userId }

    override fun revokeOthers(userId: UUID, keep: UUID) {
        sessions.values.removeIf { it.user.id == userId && it.id != keep }
    }

    override fun isActive(sessionId: UUID): Boolean = sessions.values.any { it.id == sessionId }

    override fun promote(sessionId: UUID, oldHash: String, newHash: String): Boolean {
        val session = sessions.remove(oldHash) ?: return false
        sessions[newHash] = session.verifiedAt(now)
        return true
    }

    override fun rotate(sessionId: UUID, oldHash: String, newId: UUID, newHash: String): Instant? {
        val session = sessions[oldHash]?.takeIf { it.id == sessionId } ?: return null
        if (!sessions.remove(oldHash, session)) return null
        sessions[newHash] = StoredSession(newId, session.user, session.createdAt, session.expiresAt, session.client, session.verifiedAt)
        return now
    }

    override fun clearVerified(userId: UUID) =
        sessions.replaceAll { _, session -> if (session.user.id == userId) session.verifiedAt(null) else session }

    override fun verifiedWithin(sessionId: UUID, window: Duration): Boolean = sessions.values.any {
        it.id == sessionId && mfa[it.user.id]?.enabled == true && it.verifiedAt?.isAfter(now.minus(window)) == true
    }

    override fun lock(userId: UUID) = LockedMfa(
        now, mfa[userId]?.run { MfaRecord(enabled, updatedAt, keyId, sealedSecret, lastUsedStep) },
    )

    override fun savePending(userId: UUID, keyId: String, sealedSecret: ByteArray): Boolean {
        val pending = StoredMfa(keyId, sealedSecret, now)
        return mfa.compute(userId) { _, old -> if (old?.enabled == true) old else pending } === pending
    }

    override fun enable(userId: UUID, step: Long): Boolean =
        change(userId, { !it.enabled }) { StoredMfa(it.keyId, it.sealedSecret, now, true, step) }

    override fun advanceStep(userId: UUID, step: Long): Boolean =
        change(userId, { it.enabled && it.lastUsedStep < step }) {
            StoredMfa(it.keyId, it.sealedSecret, now, true, step)
        }

    private fun change(userId: UUID, condition: (StoredMfa) -> Boolean, update: (StoredMfa) -> StoredMfa): Boolean {
        var changed = false
        mfa.computeIfPresent(userId) { _, old -> if (condition(old)) update(old).also { changed = true } else old }
        return changed
    }

    /** 쓴 코드는 지운다. */
    override fun useRecoveryCode(userId: UUID, codeHash: String): Boolean {
        var used = false
        recoveryCodes.computeIfPresent(userId) { _, codes -> used = codeHash in codes; codes - codeHash }
        return used
    }

    override fun replaceRecoveryCodes(userId: UUID, codeHashes: List<String>) {
        recoveryCodes[userId] = codeHashes.toSet()
    }

    override fun delete(userId: UUID) {
        mfa.remove(userId)
        recoveryCodes.remove(userId)
    }

    override fun reserve(scope: ThrottleScope, keyHash: String, delays: List<Int>): Duration? {
        var blocked: Duration? = null
        attempts.compute(scope to keyHash) { _, old ->
            if (old != null && old.blockedUntil.isAfter(now)) {
                blocked = Duration.between(now, old.blockedUntil)
                old
            } else {
                val current = old?.takeIf { it.windowStartedAt.isAfter(now.minus(Duration.ofHours(24))) }
                val failures = (current?.failures ?: 0) + 1
                val delay = delays[minOf(failures, delays.size) - 1]
                Attempts(failures, now.plusSeconds(delay.toLong()), current?.windowStartedAt ?: now)
            }
        }
        return blocked
    }

    override fun reset(scope: ThrottleScope, keyHash: String) {
        attempts.remove(scope to keyHash)
    }

    override fun refund(scope: ThrottleScope, keyHash: String) {
        attempts.computeIfPresent(scope to keyHash) { _, old ->
            Attempts(maxOf(old.failures - 1, 0), now, old.windowStartedAt)
        }
    }

    override fun purge(): Int = 0
}
