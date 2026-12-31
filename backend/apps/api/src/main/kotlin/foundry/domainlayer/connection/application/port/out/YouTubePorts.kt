package foundry.domainlayer.connection.application.port.out

import foundry.domainlayer.connection.domain.model.SealedSecret
import foundry.domainlayer.connection.domain.model.YouTubeChannel
import foundry.domainlayer.connection.domain.model.YouTubeConnection
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 시작한 승인. `state` 는 해시만, PKCE verifier 는 암호문만 저장한다. */
class NewYouTubeAttempt(
    val id: UUID,
    val stateHash: String,
    val channelId: UUID,
    val userId: UUID,
    val sessionId: UUID,
    val verifier: SealedSecret,
)

class UsedYouTubeAttempt(val id: UUID, val channelId: UUID, val verifier: SealedSecret)

class NewYouTubeConnection(
    val connectionId: UUID,
    val channelId: UUID,
    val authorizedBy: UUID,
    val youtubeChannel: YouTubeChannel,
    val scopes: Set<String>,
    val refreshToken: SealedSecret,
)

/** 콘텐츠 채널마다 하나인 YouTube 연결과, 진행 중인 승인. */
interface YouTubeConnectionStore {
    /** 채널의 보관과 직렬화한다. 보관한 채널이면 DB 가 거절한다. */
    fun requireActive(channelId: UUID)

    /** 같은 사용자가 이 채널에서 시작한 앞의 승인을 대신한다. 끝나는 시각을 돌려준다. */
    fun startAttempt(attempt: NewYouTubeAttempt, lifetime: Duration): Instant

    /** 시작한 세션의 살아 있는 승인을 한 번만 내준다. 다른 세션이 물으면 쓰지 않은 채로 두고 null. */
    fun useAttempt(stateHash: String, userId: UUID, sessionId: UUID): UsedYouTubeAttempt?

    fun find(channelId: UUID): YouTubeConnection?

    /** 트랜잭션이 끝날 때까지 잠근다. */
    fun lock(channelId: UUID): YouTubeConnection?

    /** 해제했거나 다시 연결해야 하면 null. */
    fun findRefreshToken(connectionId: UUID): SealedSecret?

    /**
     * 확인을 기다리는 연결로 바꾼다. 이미 확인한 연결이 있으면 그대로 두고 false.
     * @throws foundry.domainlayer.connection.domain.model.YouTubeChannelInUseException 다른 콘텐츠 채널이 연결한 YouTube 채널이다
     */
    fun saveAuthorized(connection: NewYouTubeConnection): Boolean

    /** 확인을 기다리는 바로 그 승인과 채널일 때만 바꾸고 true. */
    fun confirm(channelId: UUID, connectionId: UUID, youtubeChannelId: String, userId: UUID): Boolean

    /** 토큰이 [read] 그대로일 때만 바꾼다. 동시에 갱신한 다른 호출이 먼저 바꿨거나 해제했으면 false. */
    fun replaceRefreshToken(connectionId: UUID, read: SealedSecret, next: SealedSecret): Boolean

    /** 토큰이 [read] 그대로일 때만 지우고 다시 연결해야 하는 상태로 바꾼다. */
    fun requireReconnect(connectionId: UUID, read: SealedSecret): Boolean

    /** 토큰을 지운다. 원격 취소는 [confirmRevocation] 전까지 확인하지 못한 것으로 둔다. */
    fun disconnect(connectionId: UUID)

    fun confirmRevocation(connectionId: UUID): Boolean
}

/** 시작한 승인의 주소와 비밀값. [authorizeUri] 에도 [state] 가 들어 있다. 문자열로 새지 않게 data class 로 두지 않는다. */
class YouTubeSignIn(val authorizeUri: URI, val state: String, val verifier: String)

/** code 를 토큰으로 바꾼 결과. */
sealed interface ExchangeResult {
    /** [scopes] 는 사용자가 실제로 허락한 것이다. 일부만 허락할 수 있다. */
    class Issued(val accessToken: String, val refreshToken: String?, val scopes: Set<String>) : ExchangeResult

    /** 보내지 못했거나 거절됐다. 토큰은 없다. */
    data object Refused : ExchangeResult

    /** 토큰이 발급됐는지 모른다. code 는 한 번만 쓸 수 있어 다시 보내지 않는다. */
    data object Lost : ExchangeResult
}

/** 갱신을 한 번 요청한 결과. */
sealed interface GoogleRefresh {
    /** [refreshToken] 은 Google 이 새로 줬을 때만 있다. */
    class Refreshed(val accessToken: String, val expiresAt: Instant, val refreshToken: String?) : GoogleRefresh

    /** 승인이 취소됐거나 만료됐다. 이 토큰은 다시 쓸 수 없다. */
    data object Ended : GoogleRefresh

    /** 토큰이 아니라 요청이 틀렸다. client secret 이 바뀌었을 때처럼 서버의 설정을 고쳐야 한다. */
    data object Rejected : GoogleRefresh

    /** 보내지 못했거나 답을 잃었거나 Google 의 장애다. 같은 토큰으로 나중에 다시 해도 된다. */
    data object Deferred : GoogleRefresh
}

/** Google 의 인증 서버와 YouTube API. 요청은 모두 한 번만 보내고, 실패는 예외가 아니라 값으로 답한다. */
interface GoogleAuth {
    /** 설정이 모두 있는지. */
    val enabled: Boolean

    /** 네트워크를 쓰지 않는다. */
    fun begin(): YouTubeSignIn

    fun exchange(code: String, verifier: String): ExchangeResult

    /** 승인한 계정의 채널. 읽지 못했으면 null. */
    fun myChannels(accessToken: String): List<YouTubeChannel>?

    fun refresh(refreshToken: String): GoogleRefresh

    /** Google 이 취소했다고 답했으면 true. 이 토큰만이 아니라 앱에 준 승인 전체가 취소될 수 있다. */
    fun revoke(refreshToken: String): Boolean
}

/** DB 에 둘 비밀값을 암호화한다. 키는 설정에서 받는다. */
interface TokenCipher {
    /** 지금 키로 암호화한다. [context] 가 다르면 열리지 않아 다른 행에 옮겨 쓸 수 없다. */
    fun seal(plain: String, context: String): SealedSecret

    /** 암호화한 키가 설정에 없거나 값이 바뀌었으면 null. */
    fun open(sealed: SealedSecret, context: String): String?

    /** 지금 키로 암호화한 값인지. 아니면 다시 암호화해야 앞의 키를 설정에서 뺄 수 있다. */
    fun isCurrent(sealed: SealedSecret): Boolean
}
