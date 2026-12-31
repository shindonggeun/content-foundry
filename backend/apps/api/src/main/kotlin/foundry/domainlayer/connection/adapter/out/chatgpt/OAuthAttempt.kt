package foundry.domainlayer.connection.adapter.out.chatgpt

import foundry.domainlayer.connection.domain.model.ConnectionBlockedException
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.IssuedTokens
import foundry.domainlayer.connection.domain.model.SignInFailedException
import tools.jackson.databind.JsonNode
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64

/** 첫 등록에만 쓰는 이름이다. 저장하거나 토큰 교환에 쓰지 않는다. */
private const val DYNAMIC_CLIENT = "dynamic_agent_client"
private const val AGENT_NAME = "Content Foundry"
private const val SCOPE = "openid profile email offline_access resource.invoke $PLAN_SCOPE"
private val CLIENT_ID = Regex("[A-Za-z0-9._-]{1,200}")

private val RANDOM = SecureRandom()
private val BASE64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

internal fun randomValue(): String = BASE64.encodeToString(ByteArray(32).also(RANDOM::nextBytes))

/** PKCE 의 S256. */
internal fun codeChallenge(verifier: String): String =
    BASE64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

/** 로그인 한 번(authorization code + PKCE). 콜백을 받는 방법만 [OAuthSignIn] 과 [PastedOAuthSignIn] 이 다르다. */
internal class OAuthAttempt(
    private val endpoints: Endpoints,
    private val client: OAuthClient,
    private val discovered: Discovered,
    private val saved: Credentials,
    private val clock: Clock,
) {
    val state = randomValue()
    private val nonce = randomValue()
    private val verifier = randomValue()

    fun authorizeUri(redirectUri: String): URI {
        val query = buildMap {
            put("client_id", saved.clientId ?: DYNAMIC_CLIENT)
            if (saved.clientId == null) put("agent_name_hint", AGENT_NAME)
            put("ext_agent_host_id", saved.hostId)
            put("response_type", "code")
            put("redirect_uri", redirectUri)
            put("scope", SCOPE)
            put("resource", endpoints.api)
            put("state", state)
            put("nonce", nonce)
            put("code_challenge", codeChallenge(verifier))
            put("code_challenge_method", "S256")
        }
        return URI("${endpoints.authorize}?${formEncode(query)}")
    }

    /** [callback] 의 code 로 토큰을 받아 [keep] 에 넘긴다. 토큰을 확인하지 못했거나 [keep] 이 실패하면 해지한다. */
    fun finish(callback: Map<String, String>, redirectUri: String, keep: (clientId: String, IssuedTokens) -> Unit) {
        callback["error"]?.let { error ->
            if (error == "access_denied") throw SignInFailedException("로그인 화면에서 연결을 거부했습니다.", denied = true)
            throw SignInFailedException("로그인에 실패했습니다(${safeErrorCode(error) ?: "code 없음"}).")
        }
        val code = callback["code"]?.takeIf { it.isNotEmpty() } ?: throw SignInFailedException("로그인 응답에 code 가 없습니다.")
        val clientId = issuedClientId(callback)
        val response = try {
            client.exchange(clientId, code, verifier, redirectUri)
        } catch (e: LostResponseException) {
            // 토큰이 발급됐어도 값을 몰라 해지할 수 없다
            throw SignInFailedException("${e.message} ChatGPT 설정에서 이 앱의 연결을 확인하세요.", remoteUnconfirmed = true)
        } catch (e: ConnectionException) {
            throw SignInFailedException(e.message.orEmpty())
        } catch (_: InterruptedException) {
            // 서버가 멈추는 중이다. 요청은 이미 나갔을 수 있다
            Thread.currentThread().interrupt()
            throw SignInFailedException("토큰을 받는 중에 중단됐습니다. ChatGPT 설정에서 이 앱의 연결을 확인하세요.", remoteUnconfirmed = true)
        }
        try {
            keep(clientId, verified(response, clientId))
        } catch (e: Exception) {
            val revoked = response.text("refresh_token")?.let { client.revoke(clientId, it) } ?: false
            val reason = (e as? ConnectionException)?.message ?: "로그인을 저장하지 못했습니다(${e.javaClass.simpleName})."
            val outcome = if (revoked) "이번 로그인으로 받은 토큰은 해지했습니다." else
                "받은 토큰의 원격 해지를 확인하지 못했습니다. ChatGPT 설정에서 이 앱의 연결을 끊으세요."
            val block = (e as? ConnectionBlockedException)?.block
            throw SignInFailedException("$reason $outcome", block = block, remoteUnconfirmed = !revoked)
        }
    }

    private fun verified(response: JsonNode, clientId: String): IssuedTokens {
        val tokens = client.issuedTokens(response) ?: throw ConnectionException("토큰 응답에 필요한 값이 없습니다.")
        val idToken = response.text("id_token") ?: throw ConnectionException("토큰 응답에 ID 토큰이 없습니다.")
        verifyIdToken(idToken, client.signingKeys(discovered), endpoints.issuer, clientId, nonce, clock.instant())
        if (client.planAllowed(response) != true) {
            throw ConnectionException("이 로그인에는 플랜 사용 권한($PLAN_SCOPE)이 없어 연결하지 않습니다.")
        }
        return tokens
    }

    /** 발급된 client_id. 처음 등록할 때만 콜백에 들어 있다. */
    private fun issuedClientId(callback: Map<String, String>): String {
        val issued = callback["client_id"] ?: saved.clientId
            ?: throw SignInFailedException("로그인 응답에 발급된 client_id 가 없습니다.")
        if (saved.clientId != null && issued != saved.clientId) {
            throw SignInFailedException("로그인 응답의 client_id 가 저장된 값과 다릅니다.")
        }
        if (issued == DYNAMIC_CLIENT || !CLIENT_ID.matches(issued)) {
            throw SignInFailedException("로그인 응답의 client_id 형식이 예상과 다릅니다.")
        }
        return issued
    }
}
