package foundry.spike.chatgptplan

import tools.jackson.databind.JsonNode
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant

const val PLAN_SCOPE = "chatgpt.tokens.use.direct"

/** discovery 에서 읽은 주소. */
class Provider(val jwks: URI, val revocation: URI)

/** 인증 서버와 주고받는 요청. client secret 은 없다. */
class AuthServer(private val endpoints: Endpoints, private val http: Http, private val clock: Clock) {
    fun discover(): Provider {
        val document = http.get(endpoints.discovery).jsonOrThrow()
        if (document.text("issuer") != endpoints.issuer) throw SpikeException("인증 서버의 issuer 가 예상과 다릅니다.")
        return Provider(document.trustedUri("jwks_uri"), document.trustedUri("revocation_endpoint"))
    }

    fun signingKeys(provider: Provider): JsonNode = http.get(provider.jwks).jsonOrThrow()

    fun exchange(clientId: String, code: String, verifier: String, redirectUri: String): JsonNode = http.postForm(
        endpoints.token,
        mapOf(
            "grant_type" to "authorization_code", "client_id" to clientId, "code" to code,
            "code_verifier" to verifier, "redirect_uri" to redirectUri, "resource" to endpoints.api,
        ),
    ).jsonOrThrow()

    fun refresh(clientId: String, refreshToken: String): JsonNode = http.postForm(
        endpoints.token,
        mapOf(
            "grant_type" to "refresh_token", "client_id" to clientId,
            "refresh_token" to refreshToken, "resource" to endpoints.api,
        ),
    ).jsonOrThrow()

    /** 원격 해지를 확인했으면 true. */
    fun revoke(clientId: String, refreshToken: String): Boolean = try {
        val form = mapOf("token" to refreshToken, "token_type_hint" to "refresh_token", "client_id" to clientId)
        http.postForm(discover().revocation, form).status == 200
    } catch (_: SpikeException) {
        false
    }

    /** 갱신 응답은 [previous] 의 값을 이어받을 수 있다. 플랜 권한은 응답의 scope 로만 판단한다. */
    fun tokens(response: JsonNode, previous: Tokens? = null): Tokens {
        val access = response.text("access_token")
        val refresh = response.text("refresh_token") ?: previous?.refresh
        if (access.isNullOrBlank() || refresh.isNullOrBlank() || !response.text("token_type").equals("bearer", ignoreCase = true)) {
            throw SpikeException("토큰 응답에 필요한 값이 없습니다.")
        }
        val lifetime = response.get("expires_in")?.takeIf { it.isNumber }?.asLong() ?: throw SpikeException("토큰 응답에 만료 시간이 없습니다.")
        val planAllowed = response.text("scope")?.split(" ")?.contains(PLAN_SCOPE) ?: (previous?.planAllowed ?: false)
        return Tokens(access, refresh, clock.instant().plusSeconds(lifetime), planAllowed)
    }

    private fun JsonNode.trustedUri(field: String): URI =
        text(field)?.let { runCatching { URI(it) }.getOrNull() }?.takeIf(endpoints.trusts)
            ?: throw SpikeException("인증 서버가 알려 준 $field 주소를 믿을 수 없습니다.")
}

/** 저장된 연결로 access token 을 내준다. 갱신은 파일 잠금 안에서 한 번에 하나만 한다. */
class Session(private val store: CredentialStore, private val auth: AuthServer, private val clock: Clock) {
    class RefreshResult(val accessChanged: Boolean, val refreshChanged: Boolean, val earliestRefreshAt: String)

    /** 만료가 가까우면 먼저 갱신한다. 플랜 권한이 없으면 내주지 않는다. */
    fun accessToken(): String {
        val seen = connected()
        if (!expiresSoon(seen.second)) return allowed(seen.second)
        return allowed(store.locked { connected().let { (saved, now) -> if (expiresSoon(now)) renew(saved, now).first else now } })
    }

    fun forceRefresh(): RefreshResult = store.locked {
        val (saved, before) = connected()
        val (after, response) = renew(saved, before)
        RefreshResult(after.access != before.access, after.refresh != before.refresh, shapeOf(response.get("earliest_refresh_at")))
    }

    private fun connected(): Pair<Credentials, Tokens> {
        val saved = store.read()
        return Pair(saved ?: throw notConnected(), saved.tokens ?: throw notConnected())
    }

    private fun notConnected() = SpikeException("연결되어 있지 않습니다. 먼저 login 을 실행하세요.")

    private fun expiresSoon(tokens: Tokens) = clock.instant().isAfter(tokens.expiresAt.minus(REFRESH_MARGIN))

    private fun allowed(tokens: Tokens): String {
        if (!tokens.planAllowed) throw SpikeException("이 연결에는 플랜 사용 권한($PLAN_SCOPE)이 없어 호출하지 않습니다.")
        return tokens.access
    }

    private fun renew(saved: Credentials, before: Tokens): Pair<Tokens, JsonNode> {
        val clientId = saved.clientId ?: throw notConnected()
        val response = try {
            auth.refresh(clientId, before.refresh)
        } catch (e: Rejected) {
            if (e.error.code !in RELOGIN_CODES) throw e
            store.write(saved.withoutTokens())
            throw SpikeException("연결이 끊겼습니다(${e.error.code}). 저장된 토큰을 지웠으니 login 을 다시 실행하세요.")
        }
        val after = auth.tokens(response, before)
        store.write(saved.withTokens(clientId, after))
        return after to response
    }

    companion object {
        private val REFRESH_MARGIN: Duration = Duration.ofMinutes(5)
        private val RELOGIN_CODES = setOf(
            "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
            "refresh_token_invalidated", "refresh_token_reused",
        )

        /** `earliest_refresh_at` 은 뜻이 문서에 없다. 값 대신 모양만 알려 준다. */
        fun shapeOf(value: JsonNode?): String = when {
            value == null || value.isNull -> "없음"
            value.isNumber -> "숫자 ${value.asString().length}자리"
            value.isString && runCatching { Instant.parse(value.stringValue()) }.isSuccess -> "UTC 시각 문자열"
            value.isString -> "문자열 ${value.stringValue().length}자"
            else -> "그 밖의 형"
        }
    }
}
