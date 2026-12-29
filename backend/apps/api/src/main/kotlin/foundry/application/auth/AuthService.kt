package foundry.application.auth

import foundry.application.ResourceNotFoundException
import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import foundry.application.stableHash
import org.springframework.transaction.support.TransactionOperations
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

class AuthSettings(
    val sessionTtl: Duration,
    val mfaRequired: Boolean,
    val mfaIssuer: String,
) {
    /** 필수이거나 사용자가 켰는데 이 세션에서 아직 확인하지 않았으면 대기다. */
    fun mfaStatus(enrolled: Boolean, verifiedAt: Instant?) =
        MfaStatus(enrolled, pending = (mfaRequired || enrolled) && verifiedAt == null, verifiedAt)
}

/** [pending] 이면 2단계 인증을 마칠 때까지 일부 경로만 쓸 수 있다. */
class MfaStatus(val enrolled: Boolean, val pending: Boolean, val verifiedAt: Instant?)

/** 확인된 로그인. CSRF 토큰이 문자열로 새지 않도록 data class 로 두지 않는다. */
class Session(
    val sessionId: UUID,
    val actor: Actor,
    val tokenHash: String,
    val csrfToken: String,
    val expiresAt: Instant,
    val mfa: MfaStatus,
)

/** [token] 은 쿠키로만 내보내고 저장하지 않는다. */
class OpenedSession(val token: String, val session: Session)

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
) {
    /** 없는 사용자도 같은 비용으로 비교해 응답 시간으로 구분하지 못하게 한다. */
    private val unknownUserHash = passwords.hash(newSessionToken())

    fun login(loginId: String, password: String, client: ClientInfo): OpenedSession {
        val user = checkPassword(loginId, password, client.address) ?: throw LoginFailedException()
        val token = newSessionToken()
        sessions.create(user.id, sessionTokenHash(token), settings.sessionTtl, client)
        // 그 사이 비활성이 된 사용자면 null 이다
        return OpenedSession(token, findSession(token) ?: throw LoginFailedException())
    }

    /**
     * 비밀번호를 확인하는 유일한 곳. 시도를 먼저 세므로 막혀 있으면 비교하지 않고 [TooManyAttemptsException] 이다.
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
        sessions.revokeById(session.actor.userId, session.sessionId)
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
