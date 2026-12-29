package foundry.domainlayer.auth.application.service

import foundry.domainlayer.auth.application.port.out.SessionStore
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.UUID

class RecentMfaRequiredException : RuntimeException("최근 2단계 인증이 필요합니다")

/**
 * 계정 연결, 공개, 한도 변경처럼 민감한 요청을 접수하는 유스케이스가 부른다. 호출자의 트랜잭션에 합류한다.
 *
 * worker 에는 세션이 없으므로 나중에 실행하는 작업은 접수할 때 확인하고, 세션 ID 를 작업이나 메시지에 넣지 않는다.
 */
@Service
class RecentMfa(private val sessions: SessionStore) {
    /** TOTP 를 켜지 않은 사용자도 거절한다. */
    fun require(sessionId: UUID) {
        if (!sessions.verifiedWithin(sessionId, WINDOW)) throw RecentMfaRequiredException()
    }

    private companion object {
        val WINDOW: Duration = Duration.ofMinutes(10)
    }
}
