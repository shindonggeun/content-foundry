package foundry.domainlayer.connection.application.port.out

import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.IssuedTokens
import foundry.domainlayer.connection.domain.model.ProviderConnection
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import java.net.URI
import java.time.Duration
import java.util.UUID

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

/** 토큰의 원본. 저장소 밖의 파일 하나다. */
interface TokenFile {
    /** 잠그지 않고 지금 내용을 읽는다. 없거나 손상됐으면 null. */
    fun read(): Credentials?

    /**
     * 다른 스레드와 프로세스를 막고 실행한다. 안에서 다시 읽은 값을 기준으로 바꿔야 한다.
     * @throws foundry.domainlayer.connection.domain.model.ConnectionException [wait] 안에 잠그지 못했다. [action] 은 실행되지 않는다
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

/** 앱의 로그인. 운영자의 기기에는 콜백을 받을 프로그램이 없어 주소창에 남은 주소를 붙여넣는다. */
fun interface PastedSignIn {
    /** 인증 서버를 확인하고 로그인 한 번을 시작한다. */
    fun begin(saved: Credentials): SignInAttempt
}

interface SignInAttempt {
    /** 브라우저에서 열 주소. 식별자가 들어 있어 로그에 남기지 않는다. */
    val signInUri: URI

    /** 값을 읽기만 하고 그 주소로 요청하지 않는다. 이 로그인의 주소가 아니면 null. */
    fun read(callbackUrl: String): SignInAnswer?
}

fun interface SignInAnswer {
    /**
     * 토큰을 받는다. code 는 한 번만 쓸 수 있으므로 로그인마다 한 번만 부른다.
     * 토큰을 확인하지 못했거나 [keep] 이 실패하면 토큰을 해지하고 예외를 던진다.
     * @throws foundry.domainlayer.connection.domain.model.SignInFailedException 연결하지 못했다
     */
    fun finish(keep: (clientId: String, IssuedTokens) -> Unit)
}

/** 갱신 요청 하나의 제한 시간. 아래 두 값은 이 시간에 맞춘다. */
internal val REFRESH_TIMEOUT: Duration = Duration.ofSeconds(30)

/** 앞의 갱신이 끝나기를 기다릴 수 있는 시간. */
internal val LOCK_WAIT: Duration = REFRESH_TIMEOUT.plusSeconds(5)

/** 갱신 표시가 이보다 오래됐으면 중간에 끝난 갱신으로 본다. */
internal val REFRESH_LIMIT: Duration = REFRESH_TIMEOUT.multipliedBy(2)
