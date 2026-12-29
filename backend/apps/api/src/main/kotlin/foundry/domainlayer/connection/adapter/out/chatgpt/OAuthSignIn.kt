package foundry.domainlayer.connection.adapter.out.chatgpt

import foundry.domainlayer.connection.application.port.out.BrowserSignIn
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.IssuedTokens
import tools.jackson.databind.JsonNode
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64

/** 첫 등록에만 쓰는 이름이다. 저장하거나 토큰 교환에 쓰지 않는다. */
private const val DYNAMIC_CLIENT = "dynamic_agent_client"
private const val AGENT_NAME = "Content Foundry"
private const val SCOPE = "openid profile email offline_access resource.invoke $PLAN_SCOPE"

private val RANDOM = SecureRandom()
private val BASE64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

internal fun randomValue(): String = BASE64.encodeToString(ByteArray(32).also(RANDOM::nextBytes))

/** 브라우저 로그인(authorization code + PKCE)으로 토큰을 받는다. */
class OAuthSignIn(
    private val endpoints: Endpoints,
    private val client: OAuthClient,
    private val loginTimeout: Duration = Duration.ofMinutes(5),
    private val clock: Clock = Clock.systemUTC(),
) : BrowserSignIn {
    /** 로그인 한 번에만 쓰는 값. */
    private class Attempt {
        val state = randomValue()
        val nonce = randomValue()
        val verifier = randomValue()
    }

    override fun signIn(saved: Credentials, port: Int?, announce: (URI) -> Unit, keep: (clientId: String, IssuedTokens) -> Unit) {
        val discovered = client.discover()
        val attempt = Attempt()
        val (callback, redirectUri) = CallbackServer(port, attempt.state).use { server ->
            server.start(authorizeUri(attempt, saved, server.redirectUri))
            announce(server.startUri)
            server.await(loginTimeout) to server.redirectUri
        }
        callback["error"]?.let { error ->
            throw ConnectionException(
                if (error == "access_denied") "로그인 화면에서 연결을 거부했습니다."
                else "로그인에 실패했습니다(${safeErrorCode(error) ?: "code 없음"}).",
            )
        }
        val code = callback["code"]?.takeIf { it.isNotEmpty() } ?: throw ConnectionException("로그인 응답에 code 가 없습니다.")
        val clientId = issuedClientId(callback, saved.clientId)
        val response = try {
            client.exchange(clientId, code, attempt.verifier, redirectUri)
        } catch (e: LostResponseException) {
            // 토큰이 발급됐어도 값을 몰라 해지할 수 없다
            throw ConnectionException("${e.message} ChatGPT 설정에서 이 앱의 연결을 확인하세요.")
        }
        try {
            keep(clientId, verified(response, discovered, clientId, attempt.nonce))
        } catch (e: Exception) {
            val revoked = response.text("refresh_token")?.let { client.revoke(clientId, it) } ?: false
            val reason = (e as? ConnectionException)?.message ?: "로그인을 저장하지 못했습니다(${e.javaClass.simpleName})."
            val outcome = if (revoked) "이번 로그인으로 받은 토큰은 해지했습니다." else
                "받은 토큰의 원격 해지를 확인하지 못했습니다. ChatGPT 설정에서 이 앱의 연결을 끊으세요."
            throw ConnectionException("$reason $outcome")
        }
    }

    private fun verified(response: JsonNode, discovered: Discovered, clientId: String, nonce: String): IssuedTokens {
        val tokens = client.issuedTokens(response) ?: throw ConnectionException("토큰 응답에 필요한 값이 없습니다.")
        val idToken = response.text("id_token") ?: throw ConnectionException("토큰 응답에 ID 토큰이 없습니다.")
        verifyIdToken(idToken, client.signingKeys(discovered), endpoints.issuer, clientId, nonce, clock.instant())
        if (client.planAllowed(response) != true) {
            throw ConnectionException("이 로그인에는 플랜 사용 권한($PLAN_SCOPE)이 없어 연결하지 않습니다.")
        }
        return tokens
    }

    private fun authorizeUri(attempt: Attempt, saved: Credentials, redirectUri: String): URI {
        val challenge = MessageDigest.getInstance("SHA-256").digest(attempt.verifier.toByteArray())
        val query = buildMap {
            put("client_id", saved.clientId ?: DYNAMIC_CLIENT)
            if (saved.clientId == null) put("agent_name_hint", AGENT_NAME)
            put("ext_agent_host_id", saved.hostId)
            put("response_type", "code")
            put("redirect_uri", redirectUri)
            put("scope", SCOPE)
            put("resource", endpoints.api)
            put("state", attempt.state)
            put("nonce", attempt.nonce)
            put("code_challenge", BASE64.encodeToString(challenge))
            put("code_challenge_method", "S256")
        }
        return URI("${endpoints.authorize}?${formEncode(query)}")
    }

    /** 발급된 client_id. 처음 등록할 때만 콜백에 들어 있다. */
    private fun issuedClientId(callback: Map<String, String>, saved: String?): String {
        val issued = callback["client_id"] ?: saved ?: throw ConnectionException("로그인 응답에 발급된 client_id 가 없습니다.")
        if (saved != null && issued != saved) throw ConnectionException("로그인 응답의 client_id 가 저장된 값과 다릅니다.")
        if (issued == DYNAMIC_CLIENT || !CLIENT_ID.matches(issued)) {
            throw ConnectionException("로그인 응답의 client_id 형식이 예상과 다릅니다.")
        }
        return issued
    }

    private companion object {
        val CLIENT_ID = Regex("[A-Za-z0-9._-]{1,200}")
    }
}
