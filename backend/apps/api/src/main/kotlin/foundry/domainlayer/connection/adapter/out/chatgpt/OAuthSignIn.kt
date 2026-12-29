package foundry.domainlayer.connection.adapter.out.chatgpt

import foundry.domainlayer.connection.application.port.out.BrowserSignIn
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.IssuedTokens
import java.net.URI
import java.time.Clock
import java.time.Duration

/** 명령의 로그인. 이 프로세스가 콜백을 직접 받는다. */
class OAuthSignIn(
    private val endpoints: Endpoints,
    private val client: OAuthClient,
    private val loginTimeout: Duration = Duration.ofMinutes(5),
    private val clock: Clock = Clock.systemUTC(),
) : BrowserSignIn {
    override fun signIn(saved: Credentials, port: Int?, announce: (URI) -> Unit, keep: (clientId: String, IssuedTokens) -> Unit) {
        val attempt = OAuthAttempt(endpoints, client, client.discover(), saved, clock)
        val (callback, redirectUri) = CallbackServer(port, attempt.state).use { server ->
            server.start(attempt.authorizeUri(server.redirectUri))
            announce(server.startUri)
            server.await(loginTimeout) to server.redirectUri
        }
        attempt.finish(callback, redirectUri, keep)
    }
}
