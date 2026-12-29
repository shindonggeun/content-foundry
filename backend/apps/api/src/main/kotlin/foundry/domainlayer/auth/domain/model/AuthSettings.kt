package foundry.domainlayer.auth.domain.model

import java.time.Duration
import java.time.Instant

class AuthSettings(
    val sessionTtl: Duration,
    val mfaRequired: Boolean,
    val mfaIssuer: String,
) {
    /** 필수이거나 사용자가 켰는데 이 세션에서 아직 확인하지 않았으면 대기다. */
    fun mfaStatus(enrolled: Boolean, verifiedAt: Instant?) =
        MfaStatus(enrolled, pending = (mfaRequired || enrolled) && verifiedAt == null, verifiedAt)
}
