package foundry.domainlayer.auth.application.service

import foundry.domainlayer.auth.application.port.out.ClientInfo
import foundry.domainlayer.auth.application.port.out.DeviceSession
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.application.port.out.SessionStore
import foundry.domainlayer.auth.application.port.out.ThrottleScope
import foundry.domainlayer.auth.application.port.out.User
import foundry.domainlayer.auth.application.port.out.UserStore
import foundry.domainlayer.auth.domain.model.AuthSettings
import foundry.domainlayer.auth.domain.model.Session
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.hash.stableHash
import org.springframework.transaction.support.TransactionOperations
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.UUID

/** [token] 은 쿠키로만 내보내고 저장하지 않는다. */
class OpenedSession(val token: String, val session: Session, val cookieMaxAge: Duration)

/** 없는 사용자, 틀린 비밀번호, 비활성 사용자를 구분하지 않는다. */
class LoginFailedException : RuntimeException("로그인하지 못했습니다")

/** 요청을 처리하는 사이 세션이 폐기되거나 만료됐다. */
class SessionEndedException : RuntimeException("세션이 끝났습니다")

class AuthService(
    private val users: UserStore,
    private val sessions: SessionStore,
    private val passwords: PasswordHasher,
    private val throttle: AttemptThrottle,
    private val audit: AuditStore,
    private val tx: TransactionOperations,
    private val settings: AuthSettings,
    private val recentMfa: RecentMfa,
) {
    /** 없는 사용자도 같은 비용으로 비교해 응답 시간으로 구분하지 못하게 한다. */
    private val unknownUserHash = passwords.hash(newSessionToken())

    fun login(loginId: String, password: String, client: ClientInfo): OpenedSession {
        val user = checkPassword(loginId, password, client.address) ?: throw LoginFailedException()
        val token = newSessionToken()
        return checkNotNull(tx.execute {
            // 비밀번호 확인 뒤 변경이 끝났으면 예전 비밀번호로 새 세션을 만들 수 없다
            if (!users.lockWithPassword(user)) throw LoginFailedException()
            sessions.create(user.id, sessionTokenHash(token), settings.sessionTtl, client)
            OpenedSession(token, findSession(token) ?: throw LoginFailedException(), settings.sessionTtl)
        })
    }

    fun changePassword(
        session: Session,
        currentPassword: String,
        newPassword: String,
        address: String,
        traceId: String,
    ): OpenedSession {
        val userId = session.actor.userId
        val user = checkPassword(session.actor.loginId, currentPassword, address)?.takeIf { it.id == userId }
            ?: throw UnprocessableRequestException(mapOf("currentPassword" to "비밀번호가 올바르지 않습니다"))
        if (passwords.matches(newPassword, user.passwordHash)) {
            throw UnprocessableRequestException(mapOf("newPassword" to "현재 비밀번호와 달라야 합니다"))
        }
        val newHash = passwords.hash(newPassword)
        val token = newSessionToken()
        val tokenHash = sessionTokenHash(token)
        val newSessionId = UUID.randomUUID()

        return checkNotNull(tx.execute {
            // 잠금을 기다리는 동안 바뀐 세션과 2단계 인증 상태를 다시 확인한다
            if (!users.lockWithPassword(user)) throw SessionEndedException()
            val current = sessions.findActive(session.tokenHash) ?: throw SessionEndedException()
            val mfa = settings.mfaStatus(current.mfaEnrolled, current.mfaVerifiedAt)
            if (mfa.pending) throw SessionEndedException()
            if (mfa.enrolled) recentMfa.require(current.sessionId)

            val rotatedAt = sessions.rotate(current.sessionId, session.tokenHash, newSessionId, tokenHash)
                ?: throw SessionEndedException()
            users.updatePassword(userId, newHash)
            sessions.revokeOthers(userId, keep = newSessionId)
            audit.record(AuditEvent(userId, channelId = null, "PASSWORD_CHANGED", "USER", userId, traceId))

            val rotated = Session(newSessionId, current.actor, tokenHash, csrfToken(token), current.expiresAt, mfa)
            OpenedSession(token, rotated, Duration.between(rotatedAt, current.expiresAt))
        })
    }

    /**
     * 계정의 현재 비밀번호를 확인한다. 시도를 먼저 세므로 막혀 있으면 비교하지 않고 [TooManyAttemptsException] 이다.
     * 트랜잭션 밖에서 부른다. 비교하는 동안 DB 연결을 잡지 않는다.
     */
    fun checkPassword(loginId: String, password: String, address: String): User? {
        val account = loginId.lowercase()
        throttle.reserve(ThrottleScope.ADDRESS, address)
        try {
            throttle.reserve(ThrottleScope.ACCOUNT, account)
        } catch (e: TooManyAttemptsException) {
            // 비밀번호를 비교하지 않는다. 막힌 계정을 다시 눌렀다고 같은 주소의 다른 사용자까지 막지 않는다
            throttle.refund(ThrottleScope.ADDRESS, address)
            throw e
        }
        val user = users.findByLoginId(account)
        val matched = passwords.matches(password, user?.passwordHash ?: unknownUserHash)
        if (user == null || !matched || !user.enabled) return null
        throttle.reset(ThrottleScope.ACCOUNT, account)
        // 0 으로 되돌리면 자기 계정으로 로그인해 주소 제한을 없앨 수 있다
        throttle.refund(ThrottleScope.ADDRESS, address)
        return user
    }

    /** 토큰이 아니라 세션으로 끝낸다. 다른 탭의 2단계 인증이 그 사이 토큰을 바꿨어도 끝난다. */
    fun logout(session: Session) {
        if (!sessions.revokeById(session.actor.userId, session.sessionId)) throw SessionEndedException()
    }

    fun findSession(token: String): Session? {
        val tokenHash = sessionTokenHash(token)
        return sessions.findActive(tokenHash)?.let {
            val mfa = settings.mfaStatus(it.mfaEnrolled, it.mfaVerifiedAt)
            Session(it.sessionId, it.actor, tokenHash, csrfToken(token), it.expiresAt, mfa)
        }
    }

    /** 오래 열린 스트림이 도중에 다시 본다. 폐기나 만료, 비활성 사용자, 2단계 인증 대기면 false. 만료를 늘리지 않는다. */
    fun isUsable(session: Session): Boolean = sessions.findActive(session.tokenHash)
        ?.let { !settings.mfaStatus(it.mfaEnrolled, it.mfaVerifiedAt).pending } ?: false

    fun listSessions(session: Session): List<DeviceSession> = sessions.listActive(session.actor.userId)

    fun revokeSession(session: Session, sessionId: UUID, traceId: String) = tx.executeWithoutResult {
        val userId = session.actor.userId
        if (!sessions.revokeById(userId, sessionId)) throw ResourceNotFoundException()
        audit.record(AuditEvent(userId, channelId = null, "SESSION_REVOKED", "SESSION", sessionId, traceId))
    }

    /** 이미 있는 로그인 ID 면 비밀번호도 권한도 바꾸지 않고 false. */
    fun registerAdmin(loginId: String, password: String): Boolean =
        users.insertAdmin(loginId.lowercase(), passwords.hash(password))
}

private val random = SecureRandom()

internal fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

internal fun newSessionToken(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32))

internal fun sessionTokenHash(token: String): String = stableHash("session-v1", token)

/** 접두어가 달라 DB 의 해시를 읽어도 CSRF 토큰을 알 수 없다. 같은 토큰의 CSRF 토큰은 늘 같다. */
internal fun csrfToken(token: String): String = stableHash("csrf-v1", token)
