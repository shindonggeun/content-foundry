package foundry.domainlayer.connection.adapter.out.chatgpt

import foundry.domainlayer.connection.application.port.out.AuthServer
import foundry.domainlayer.connection.application.port.out.REFRESH_TIMEOUT
import foundry.domainlayer.connection.application.port.out.RefreshResult
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.IssuedTokens
import tools.jackson.databind.JsonNode
import java.net.URI
import java.time.Clock
import java.time.Duration

internal const val PLAN_SCOPE = "chatgpt.tokens.use.direct"

/** discovery 에서 읽은 주소. */
internal class Discovered(val jwks: URI, val revocation: URI)

/** 인증 서버와 주고받는 요청. client secret 은 없다. */
class OAuthClient(
    private val endpoints: Endpoints,
    private val clock: Clock = Clock.systemUTC(),
    private val requestTimeout: Duration = REFRESH_TIMEOUT,
    /** discovery 를 포함한 시간. 해제 요청이 오래 기다리지 않게 한다. */
    private val revokeTimeout: Duration = Duration.ofSeconds(10),
) : AuthServer {
    private val http = Http(connectTimeout = Duration.ofSeconds(5))

    override fun refresh(clientId: String, refreshToken: String): RefreshResult {
        val form = mapOf(
            "grant_type" to "refresh_token", "client_id" to clientId,
            "refresh_token" to refreshToken, "resource" to endpoints.api,
        )
        val reply = try {
            http.postForm(endpoints.token, form, requestTimeout)
        } catch (e: NotSentException) {
            return RefreshResult.Deferred(e.reason)
        } catch (e: LostResponseException) {
            return RefreshResult.Unusable(e.reason)
        }
        if (reply.status != 200) {
            val code = reply.errorCode()
            return if (code in DEAD_TOKEN_CODES) RefreshResult.Unusable("$code") else RefreshResult.Deferred("status_${reply.status}")
        }
        val response = reply.json()
        val tokens = response?.let { issuedTokens(it, previousRefresh = refreshToken) }
            ?: return RefreshResult.Unusable("unreadable_response")
        // scope 가 없으면 권한이 그대로라는 뜻이다(RFC 6749 5.1)
        if (planAllowed(response) == false) return RefreshResult.Unusable("plan_scope_removed")
        return RefreshResult.Refreshed(tokens)
    }

    override fun revoke(clientId: String, refreshToken: String): Boolean = try {
        val deadline = System.nanoTime() + revokeTimeout.toNanos()
        val revocation = discover(revokeTimeout).revocation
        val form = mapOf("token" to refreshToken, "token_type_hint" to "refresh_token", "client_id" to clientId)
        http.postForm(revocation, form, Duration.ofNanos(deadline - System.nanoTime())).status == 200
    } catch (_: Exception) {
        // 중단 신호로 끝나도 표시를 되살리지 않는다. 되살리면 뒤이어 토큰을 지우는 파일 쓰기가 실패한다
        false
    }

    internal fun discover(timeout: Duration = requestTimeout): Discovered {
        val document = accepted(http.get(endpoints.discovery, timeout))
        if (document.text("issuer") != endpoints.issuer) throw ConnectionException("인증 서버의 issuer 가 예상과 다릅니다.")
        return Discovered(document.trustedUri("jwks_uri"), document.trustedUri("revocation_endpoint"))
    }

    internal fun signingKeys(discovered: Discovered): JsonNode = accepted(http.get(discovered.jwks, requestTimeout))

    /** 4xx 만 거절이다. 5xx 와 그 밖의 답은 게이트웨이가 대신 낸 것일 수 있어 토큰이 발급됐는지 모른다. */
    internal fun exchange(clientId: String, code: String, verifier: String, redirectUri: String): JsonNode {
        val form = mapOf(
            "grant_type" to "authorization_code", "client_id" to clientId, "code" to code,
            "code_verifier" to verifier, "redirect_uri" to redirectUri, "resource" to endpoints.api,
        )
        val reply = http.postForm(endpoints.token, form, requestTimeout)
        if (reply.status != 200 && reply.status !in 400..499) throw LostResponseException("status_${reply.status}")
        return accepted(reply)
    }

    /** 필요한 값이 없으면 null. 갱신 응답에 refresh token 이 없으면 [previousRefresh] 를 이어 쓴다. */
    internal fun issuedTokens(response: JsonNode, previousRefresh: String? = null): IssuedTokens? {
        val access = response.text("access_token")
        val refresh = response.text("refresh_token") ?: previousRefresh
        val lifetime = response.get("expires_in")?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
        val bearer = response.text("token_type").equals("bearer", ignoreCase = true)
        if (access.isNullOrBlank() || refresh.isNullOrBlank() || !bearer || lifetime !in LIFETIME_SECONDS) return null
        val now = clock.instant()
        return IssuedTokens(access, refresh, issuedAt = now, expiresAt = now.plusSeconds(lifetime!!))
    }

    /** 응답에 scope 가 없으면 null. */
    internal fun planAllowed(response: JsonNode): Boolean? = response.text("scope")?.split(" ")?.contains(PLAN_SCOPE)

    private fun accepted(reply: Reply): JsonNode {
        if (reply.status != 200) {
            throw ConnectionException("인증 서버가 요청을 거절했습니다(${reply.status}, ${reply.errorCode() ?: "code 없음"}).")
        }
        return reply.json() ?: throw LostResponseException("unreadable_response")
    }

    private fun JsonNode.trustedUri(field: String): URI =
        text(field)?.let { runCatching { URI(it) }.getOrNull() }?.takeIf(endpoints.trusts)
            ?: throw ConnectionException("인증 서버가 알려 준 $field 주소를 믿을 수 없습니다.")

    private companion object {
        /** 이 코드로 거절되면 refresh token 이 폐기됐다. 그 밖의 거절에서는 토큰을 버리지 않는다. */
        val DEAD_TOKEN_CODES = setOf(
            "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
            "refresh_token_invalidated", "refresh_token_reused",
        )
        /** 1분도 못 쓰는 토큰은 계속 갱신하게 되므로 잘못된 응답으로 본다. */
        val LIFETIME_SECONDS = 60L..Duration.ofDays(366).toSeconds()
    }
}
