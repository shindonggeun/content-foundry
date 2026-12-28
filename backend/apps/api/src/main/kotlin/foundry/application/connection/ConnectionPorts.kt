package foundry.application.connection

import org.springframework.transaction.support.TransactionSynchronizationManager
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 화면이나 로그에 그대로 보여도 되는 문장만 담는다. 원인 예외는 토큰이나 주소가 섞일 수 있어 붙이지 않는다. */
open class ConnectionException(message: String) : RuntimeException(message)

enum class ConnectionStatus { CONNECTED, RELOGIN_REQUIRED, DISCONNECTED }

/** 해제할 때 인증 서버가 토큰을 폐기했는지. */
enum class RemoteRevocation { CONFIRMED, UNCONFIRMED }

/** DB 에 저장한 연결. [ownerActive] 는 연결한 사용자가 지금도 활성 관리자인지다. */
class ProviderConnection(
    val connectionId: UUID,
    val status: ConnectionStatus,
    val connectedBy: UUID,
    val ownerActive: Boolean,
    val connectedAt: Instant,
    val lastRefreshedAt: Instant?,
    val scheduledUseConsentedAt: Instant?,
    val remoteRevocation: RemoteRevocation?,
) {
    /** 사람이 없는 예약 작업을 돌려도 되는지. 거절 이유가 필요하면 [ChatGptAccess] 를 쓴다. */
    val allowsScheduledUse get() = status == ConnectionStatus.CONNECTED && ownerActive && scheduledUseConsentedAt != null
}

/** ChatGPT 연결의 상태. 바꾸는 문장은 모두 [ProviderConnection.connectionId] 가 그대로일 때만 적용된다. */
interface ConnectionStore {
    fun find(): ProviderConnection?

    /** 새 연결로 바꾼다. 앞 연결의 동의, 갱신 시각, 해지 결과는 비운다. */
    fun connect(connectionId: UUID, userId: UUID)

    fun markRefreshed(connectionId: UUID)

    /** 동의도 함께 끈다. 이미 연결된 상태가 아니면 바꾸지 않는다. */
    fun requireRelogin(connectionId: UUID)

    /**
     * 바꿨으면 true. 이미 해제한 연결은 확인하지 못했던 해지를 이번에 확인했을 때만 바꾼다.
     */
    fun disconnect(connectionId: UUID, revocation: RemoteRevocation): Boolean

    /** 새로 켰으면 true. 이미 켜져 있거나 연결된 상태가 아니면 바꾸지 않고 false. */
    fun consentToScheduledUse(connectionId: UUID): Boolean

    /** 새로 껐으면 true. */
    fun withdrawScheduledUse(connectionId: UUID): Boolean
}

/** 새로 발급된 토큰. 값이 로그에 찍히지 않도록 토큰을 담는 타입은 data class 로 만들지 않는다. */
class IssuedTokens(val access: String, val refresh: String, val issuedAt: Instant, val expiresAt: Instant) {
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

/** 토큰의 원본. 저장소 밖의 파일 하나다. */
interface TokenFile {
    /** 잠그지 않고 지금 내용을 읽는다. 없거나 손상됐으면 null. */
    fun read(): Credentials?

    /**
     * 다른 스레드와 프로세스를 막고 실행한다. 안에서 다시 읽은 값을 기준으로 바꿔야 한다.
     * @throws ConnectionException [wait] 안에 잠그지 못했다. [action] 은 실행되지 않는다
     */
    fun <T> locked(wait: Duration, action: () -> T): T

    /** [locked] 안에서만 부른다. */
    fun write(credentials: Credentials)

    /** [locked] 안에서만 부른다. 등록 정보는 남기고 토큰만 지운다. 손상된 파일은 통째로 지운다. */
    fun clearTokens()
}

sealed interface RefreshResult {
    class Refreshed(val tokens: IssuedTokens) : RefreshResult

    /** 토큰이 폐기됐거나 갱신됐는지 알 수 없다. 다시 보내지 않고 로그인부터 해야 한다. */
    class Unusable(val reason: String) : RefreshResult

    /** 요청이 닿지 않았거나, 서버가 다른 오류로 답했다. 저장한 토큰을 그대로 둔다. */
    class Deferred(val reason: String) : RefreshResult
}

/** 인증 서버. 한 번 부르면 요청도 한 번만 보낸다. */
interface AuthServer {
    fun refresh(clientId: String, refreshToken: String): RefreshResult

    /** 폐기를 확인했으면 true. 실패해도 예외를 던지지 않는다. */
    fun revoke(clientId: String, refreshToken: String): Boolean
}

interface BrowserSignIn {
    /**
     * 브라우저 로그인을 기다려 토큰을 받는다. 브라우저에서 열 주소는 [announce] 로 알린다.
     * 토큰을 확인하지 못했거나 [keep] 이 실패하면 토큰을 해지하고 예외를 던진다.
     *
     * [port] 를 주면 그 포트에서만 결과를 받는다.
     */
    fun signIn(saved: Credentials, port: Int?, announce: (URI) -> Unit, keep: (clientId: String, IssuedTokens) -> Unit)
}

/** 갱신 요청 하나의 제한 시간. 아래 두 값은 이 시간에 맞춘다. */
internal val REFRESH_TIMEOUT: Duration = Duration.ofSeconds(30)

/** 앞의 갱신이 끝나기를 기다릴 수 있는 시간. */
internal val LOCK_WAIT: Duration = REFRESH_TIMEOUT.plusSeconds(5)

/** 갱신 표시가 이보다 오래됐으면 중간에 끝난 갱신으로 본다. */
internal val REFRESH_LIMIT: Duration = REFRESH_TIMEOUT.multipliedBy(2)

/** 토큰 파일을 잠그거나 외부를 부르는 동안 DB 연결을 잡고 있지 않게 한다. */
internal fun requireNoTransaction() = check(!TransactionSynchronizationManager.isActualTransactionActive()) {
    "토큰과 공급사 호출은 DB 트랜잭션 밖에서 다뤄야 합니다"
}
