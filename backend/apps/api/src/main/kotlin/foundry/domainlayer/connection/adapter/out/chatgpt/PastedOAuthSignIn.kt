package foundry.domainlayer.connection.adapter.out.chatgpt

import foundry.domainlayer.connection.application.port.out.PastedSignIn
import foundry.domainlayer.connection.application.port.out.SignInAnswer
import foundry.domainlayer.connection.application.port.out.SignInAttempt
import foundry.domainlayer.connection.domain.model.Credentials
import java.time.Clock

/** 앱의 로그인. 브라우저가 [REDIRECT_URI] 를 열지 못하고 멈추면 그 주소를 붙여넣은 값으로 받는다. */
class PastedOAuthSignIn(
    private val endpoints: Endpoints,
    private val client: OAuthClient,
    private val clock: Clock = Clock.systemUTC(),
) : PastedSignIn {
    override fun begin(saved: Credentials): SignInAttempt {
        val attempt = OAuthAttempt(endpoints, client, client.discover(), saved, clock)
        return object : SignInAttempt {
            override val signInUri = attempt.authorizeUri(REDIRECT_URI)

            override fun read(callbackUrl: String): SignInAnswer? {
                // 글자로 비교한다. URI 로 풀면 `127.0.0.1:1455@다른.호스트` 같은 주소의 해석을 믿어야 한다
                val url = callbackUrl.trim().substringBefore('#')
                if (!url.startsWith("$REDIRECT_URI?")) return null
                val callback = parseQuery(url.removePrefix("$REDIRECT_URI?"))?.takeIf { it.hasState(attempt.state) } ?: return null
                return SignInAnswer { keep -> attempt.finish(callback, REDIRECT_URI, keep) }
            }
        }
    }

    private companion object {
        /** 이 서버가 열지 않는다. OpenAI 가 로그인 결과를 이 모양의 주소로만 보낸다. */
        const val REDIRECT_URI = "http://127.0.0.1:1455/auth/callback"
    }
}
