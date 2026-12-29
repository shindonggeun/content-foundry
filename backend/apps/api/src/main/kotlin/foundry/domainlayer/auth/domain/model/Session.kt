package foundry.domainlayer.auth.domain.model

import java.time.Instant
import java.util.UUID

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
