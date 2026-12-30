package foundry.domainlayer.connection.domain.model

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 파일로 복구할 수 있는 갱신 정보. refresh가 그대로인 응답도 새 발급으로 구별한다. */
class RefreshGrant(val refresh: String, val issuedAt: Instant, val expiresAt: Instant, val generation: UUID) {
    init {
        require(refresh.isNotBlank())
    }
}

/** access는 이 프로세스가 직접 받은 경우만 있다. 비밀값이 로그에 찍히지 않도록 data class로 만들지 않는다. */
class IssuedTokens(val access: String?, val grant: RefreshGrant) {
    constructor(access: String, refresh: String, issuedAt: Instant, expiresAt: Instant) :
        this(access, RefreshGrant(refresh, issuedAt, expiresAt, UUID.randomUUID()))

    val refresh get() = grant.refresh
    val issuedAt get() = grant.issuedAt
    val expiresAt get() = grant.expiresAt

    /** 이 시각이 지나면 갱신한다. 수명이 짧은 토큰을 받자마자 다시 갱신하지 않게 수명의 절반까지는 쓴다. */
    val refreshAt: Instant = expiresAt.minus(minOf(Duration.ofMinutes(5), Duration.between(issuedAt, expiresAt).dividedBy(2)))
}

/**
 * 파일에 있는 토큰.
 *
 * [refreshStartedAt] 은 갱신 요청을 보내기 직전에 적고 결과를 확실히 알 때만 지운다. 잠금을 잡았는데 남아 있으면
 * 앞의 갱신이 중간에 끝난 것이라, 서버가 refresh token 을 이미 바꿨는지 알 수 없다.
 */
class StoredTokens(
    val connectionId: UUID,
    val issued: IssuedTokens,
    val refreshStartedAt: Instant? = null,
    /** 이 시각 전에는 갱신을 다시 보내지 않는다. */
    val retryAt: Instant? = null,
)

/** [hostId] 는 이 서버의 식별자, [clientId] 는 첫 로그인에서 발급받은 값이다. 연결을 해제해도 둘은 남는다. */
class Credentials(val hostId: String, val clientId: String?, val tokens: StoredTokens?) {
    init {
        require(tokens == null || clientId != null) { "토큰에는 client_id 가 필요합니다" }
    }

    fun with(tokens: StoredTokens?) = Credentials(hostId, clientId, tokens)
}
