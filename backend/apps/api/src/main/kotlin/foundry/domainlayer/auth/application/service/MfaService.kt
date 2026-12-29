package foundry.domainlayer.auth.application.service

import foundry.domainlayer.auth.application.port.out.ClientInfo
import foundry.domainlayer.auth.application.port.out.LockedMfa
import foundry.domainlayer.auth.application.port.out.MfaRecord
import foundry.domainlayer.auth.application.port.out.MfaStore
import foundry.domainlayer.auth.application.port.out.SecretCipher
import foundry.domainlayer.auth.application.port.out.SessionStore
import foundry.domainlayer.auth.application.port.out.ThrottleScope
import foundry.domainlayer.auth.domain.model.AuthSettings
import foundry.domainlayer.auth.domain.model.MfaStatus
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.auth.domain.model.Totp
import foundry.domainlayer.auth.domain.model.base32
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.UnprocessableRequestException
import foundry.global.hash.stableHash
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 지금 2단계 인증 상태에서는 할 수 없다. 이미 켰거나, 켜지 않았거나, 등록 시간이 지났거나, 서버에 키가 없다. */
class MfaStateConflictException : RuntimeException("지금 2단계 인증 상태에서는 할 수 없습니다")

/** 등록을 시작할 때 한 번만 내보낸다. [secret] 은 Base32 다. */
class TotpEnrollment(val secret: String, val otpauthUri: String)

/** 2단계 인증(TOTP, 복구 코드)의 등록, 확인, 해제. */
class MfaService(
    private val auth: AuthService,
    private val mfa: MfaStore,
    private val sessions: SessionStore,
    private val cipher: SecretCipher,
    private val throttle: AttemptThrottle,
    private val audit: AuditStore,
    private val tx: TransactionOperations,
    private val settings: AuthSettings,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 이미 켜져 있으면 거절한다. 비밀번호만 아는 사람이 비밀값을 바꾸지 못하게 한다. */
    fun startEnrollment(session: Session, password: String, client: ClientInfo): TotpEnrollment {
        val actor = session.actor
        val matched = auth.checkPassword(actor.loginId, password, client.address) != null
        val keyId = cipher.keyId
        if (keyId == null || session.mfa.enrolled) throw MfaStateConflictException()
        if (!matched) {
            log.warn("2단계 인증 등록의 비밀번호가 틀렸습니다. 사용자 {}", actor.userId)
            throw UnprocessableRequestException(mapOf("password" to "비밀번호가 올바르지 않습니다"))
        }
        val secret = randomBytes(Totp.SECRET_BYTES)
        val sealed = cipher.seal(secret, aad(actor.userId))
        tx.executeWithoutResult {
            // 다른 요청이 앞의 비밀값을 확인하는 도중에 덮어쓰지 않게 한다
            mfa.lock(actor.userId)
            requireActive(session)
            if (!mfa.savePending(actor.userId, keyId, sealed)) throw MfaStateConflictException()
        }
        val encoded = base32(secret)
        return TotpEnrollment(encoded, Totp.uri(settings.mfaIssuer, actor.loginId, encoded))
    }

    /** TOTP 를 켜고 다른 세션을 끝낸다. 복구 코드는 이때 한 번만 내보낸다. */
    fun confirmEnrollment(session: Session, code: String, traceId: String): Pair<OpenedSession, List<String>> =
        attempt(session) { userId, locked ->
            val pending = locked.record?.takeIf { !it.enabled && it.updatedAt > locked.now - ENROLLMENT_TTL }
                ?: throw MfaStateConflictException()
            val step = matchingStep(userId, pending, code, locked.now) ?: rejectCode(userId)
            if (!mfa.enable(userId, step)) throw MfaStateConflictException()
            val codes = newRecoveryCodes(userId)
            val opened = verified(session, locked.now)
            sessions.revokeOthers(userId, keep = session.sessionId)
            record(userId, "MFA_ENABLED", traceId)
            opened to codes
        }

    /** 대기 세션을 풀거나, 이미 확인한 세션의 확인 시각을 새로 적는다. */
    fun verify(session: Session, code: String, traceId: String): OpenedSession = attempt(session) { userId, locked ->
        useCode(userId, locked, code, traceId)
        verified(session, locked.now)
    }

    /** TOTP 와 복구 코드를 지우고 다른 세션을 끝낸다. 필수 설정이면 이 세션도 다시 등록할 때까지 대기다. */
    fun disable(session: Session, code: String, traceId: String): Session = attempt(session) { userId, locked ->
        requireActive(session)
        useCode(userId, locked, code, traceId)
        mfa.delete(userId)
        sessions.revokeOthers(userId, keep = session.sessionId)
        sessions.clearVerified(userId)
        record(userId, "MFA_DISABLED", traceId)
        session.withMfa(settings.mfaStatus(enrolled = false, verifiedAt = null))
    }

    /** 이전 복구 코드는 모두 지운다. */
    fun replaceRecoveryCodes(session: Session, code: String, traceId: String): List<String> =
        attempt(session) { userId, locked ->
            requireActive(session)
            useCode(userId, locked, code, traceId)
            newRecoveryCodes(userId).also { record(userId, "MFA_RECOVERY_CODES_REPLACED", traceId) }
        }

    /** 시도를 먼저 세고 [change] 를 한 트랜잭션으로 돌린다. 세션이 아니라 사용자로 세어 다시 로그인해도 이어진다. */
    private fun <T : Any> attempt(session: Session, change: (UUID, LockedMfa) -> T): T {
        val userId = session.actor.userId
        throttle.reserve(ThrottleScope.MFA, userId.toString())
        val result = checkNotNull(tx.execute { change(userId, mfa.lock(userId)) })
        throttle.reset(ThrottleScope.MFA, userId.toString())
        return result
    }

    /** 잠금을 기다리는 사이 다른 기기가 이 세션을 끝냈으면 아무것도 바꾸지 않는다. */
    private fun requireActive(session: Session) {
        if (!sessions.isActive(session.sessionId)) throw SessionEndedException()
    }

    /** 켜져 있는 TOTP 의 코드나 복구 코드를 한 번 쓴다. 틀리면 예외로 전부 롤백한다. */
    private fun useCode(userId: UUID, locked: LockedMfa, code: String, traceId: String) {
        val record = locked.record?.takeIf { it.enabled } ?: throw MfaStateConflictException()
        if (TOTP_CODE.matches(code)) {
            val step = matchingStep(userId, record, code, locked.now)
            if (step == null || !mfa.advanceStep(userId, step)) rejectCode(userId)
        } else {
            if (!mfa.useRecoveryCode(userId, recoveryCodeHash(userId, code))) rejectCode(userId)
            record(userId, "MFA_RECOVERY_CODE_USED", traceId)
        }
    }

    private fun matchingStep(userId: UUID, record: MfaRecord, code: String, now: Instant): Long? {
        val secret = cipher.open(record.keyId, record.sealedSecret, aad(userId))
        return Totp.matchingStep(secret, code, now, after = record.lastUsedStep)
    }

    /** 비밀번호가 샜다는 신호일 수 있어 누구의 것인지 남긴다. */
    private fun rejectCode(userId: UUID): Nothing {
        log.warn("2단계 인증 코드가 틀렸습니다. 사용자 {}", userId)
        throw UnprocessableRequestException(mapOf("code" to "코드가 올바르지 않거나 이미 쓴 코드입니다"))
    }

    /** 확인할 때마다 토큰을 바꾼다. 미리 심거나 훔친 쿠키가 확인된 세션이나 최근 인증을 얻지 못한다. */
    private fun verified(session: Session, now: Instant): OpenedSession {
        val token = newSessionToken()
        val tokenHash = sessionTokenHash(token)
        if (!sessions.promote(session.sessionId, session.tokenHash, tokenHash)) throw SessionEndedException()
        val status = settings.mfaStatus(enrolled = true, verifiedAt = now)
        return OpenedSession(
            token, session.withMfa(status, tokenHash, csrfToken(token)), Duration.between(now, session.expiresAt),
        )
    }

    private fun newRecoveryCodes(userId: UUID): List<String> {
        val codes = List(RECOVERY_CODES) { base32(randomBytes(10)).lowercase().chunked(4).joinToString("-") }
        mfa.replaceRecoveryCodes(userId, codes.map { recoveryCodeHash(userId, it) })
        return codes
    }

    /** 대소문자와 `-` 는 구분하지 않는다. */
    private fun recoveryCodeHash(userId: UUID, code: String) =
        stableHash("mfa-recovery-v1", userId.toString(), code.lowercase().replace("-", ""))

    private fun aad(userId: UUID) = "mfa-totp-v1:$userId"

    private fun record(userId: UUID, action: String, traceId: String) =
        audit.record(AuditEvent(userId, channelId = null, action, "USER", userId, traceId))

    private fun Session.withMfa(status: MfaStatus, tokenHash: String = this.tokenHash, csrf: String = csrfToken) =
        Session(sessionId, actor, tokenHash, csrf, expiresAt, status)

    private companion object {
        const val RECOVERY_CODES = 10

        /** 등록을 시작하고 이 안에 확인해야 한다. */
        val ENROLLMENT_TTL: Duration = Duration.ofMinutes(10)
        val TOTP_CODE = Regex("[0-9]{6}")
    }
}
