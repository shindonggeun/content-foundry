package foundry.domainlayer.auth.application.service

import foundry.domainlayer.auth.application.port.out.ActiveSession
import foundry.domainlayer.auth.application.port.out.MfaStore
import foundry.domainlayer.auth.application.port.out.SessionStore
import foundry.domainlayer.auth.domain.model.Session
import org.springframework.stereotype.Service

@Service
class LockedSessions(private val sessions: SessionStore, private val mfa: MfaStore) {
    /** 호출자의 트랜잭션에서 사용자 행을 잠근 뒤 세션, 권한, TOTP 상태를 다시 읽는다. */
    fun requireActive(session: Session): ActiveSession {
        val userId = session.actor.userId
        mfa.lock(userId)
        val current = sessions.findActive(session.tokenHash)
            ?.takeIf { it.sessionId == session.sessionId && it.actor.userId == userId }
            ?: throw SessionEndedException()
        // 해제한 세션이 2단계 인증 대기로 돌아갔을 수 있어 다음 요청에서 다시 인증한다
        if (session.mfa.enrolled && !current.mfaEnrolled) throw SessionEndedException()
        return current
    }
}
