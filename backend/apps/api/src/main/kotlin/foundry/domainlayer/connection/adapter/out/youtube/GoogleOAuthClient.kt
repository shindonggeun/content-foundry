package foundry.domainlayer.connection.adapter.out.youtube

import foundry.domainlayer.connection.adapter.out.chatgpt.Http
import foundry.domainlayer.connection.adapter.out.chatgpt.LostResponseException
import foundry.domainlayer.connection.adapter.out.chatgpt.NotSentException
import foundry.domainlayer.connection.adapter.out.chatgpt.Reply
import foundry.domainlayer.connection.adapter.out.chatgpt.codeChallenge
import foundry.domainlayer.connection.adapter.out.chatgpt.formEncode
import foundry.domainlayer.connection.adapter.out.chatgpt.randomValue
import foundry.domainlayer.connection.adapter.out.chatgpt.text
import foundry.domainlayer.connection.application.port.out.ExchangeResult
import foundry.domainlayer.connection.application.port.out.GoogleAuth
import foundry.domainlayer.connection.application.port.out.GoogleRefresh
import foundry.domainlayer.connection.application.port.out.YouTubeSignIn
import foundry.domainlayer.connection.domain.model.YOUTUBE_SCOPES
import foundry.domainlayer.connection.domain.model.YouTubeChannel
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import java.net.URI
import java.time.Duration
import java.time.Instant

/** 로그에는 요청의 이름, 상태 코드, 정해진 모양의 오류 코드만 남긴다. 응답의 문장에는 토큰이나 계정이 섞일 수 있다. */
class GoogleOAuthClient(
    private val endpoints: GoogleEndpoints,
    private val settings: YouTubeProperties,
    /** 화면 서버가 30초에 끊는다. 콜백은 두 번 부르므로 요청마다 짧게 기다린다. */
    private val timeout: Duration = Duration.ofSeconds(10),
) : GoogleAuth {
    private val log = LoggerFactory.getLogger(javaClass)
    private val http = Http(connectTimeout = Duration.ofSeconds(5))

    override val enabled: Boolean get() = settings.enabled

    override fun begin(): YouTubeSignIn {
        val state = randomValue()
        val verifier = randomValue()
        val query = mapOf(
            "response_type" to "code",
            "client_id" to settings.clientId,
            "redirect_uri" to settings.redirectUri,
            "scope" to YOUTUBE_SCOPES.joinToString(" "),
            "state" to state,
            "code_challenge" to codeChallenge(verifier),
            "code_challenge_method" to "S256",
            // 둘이 함께 있어야 전에 승인한 계정에도 refresh token 을 다시 준다
            "access_type" to "offline",
            "prompt" to "consent",
        )
        return YouTubeSignIn(URI("${endpoints.authorize}?${formEncode(query)}"), state, verifier)
    }

    override fun exchange(code: String, verifier: String): ExchangeResult {
        val form = mapOf(
            "grant_type" to "authorization_code", "client_id" to settings.clientId, "client_secret" to settings.clientSecret,
            "code" to code, "code_verifier" to verifier, "redirect_uri" to settings.redirectUri,
        )
        return when (val answer = ask("토큰 교환") { http.postForm(endpoints.token, form, timeout) }) {
            Answer.NotSent -> ExchangeResult.Refused
            Answer.Lost -> ExchangeResult.Lost
            // 5xx 와 그 밖의 답은 게이트웨이가 대신 낸 것일 수 있어 토큰이 발급됐는지 모른다
            is Answer.Refused -> if (answer.status in 400..499) ExchangeResult.Refused else ExchangeResult.Lost
            is Answer.Accepted -> {
                val body = answer.reply.json()
                val accessToken = body?.secret("access_token") ?: return ExchangeResult.Lost
                val scopes = body.text("scope").orEmpty().split(" ").filterTo(mutableSetOf()) { it.isNotEmpty() }
                ExchangeResult.Issued(accessToken, body.secret("refresh_token"), scopes)
            }
        }
    }

    override fun myChannels(accessToken: String): List<YouTubeChannel>? {
        val answer = ask("채널 조회") { http.get(endpoints.myChannels, timeout, bearer = accessToken) }
        val body = (answer as? Answer.Accepted)?.reply?.json() ?: return null
        // 채널이 없을 때 빈 배열인지 필드가 빠지는지 문서에 없어 둘 다 받는다
        val items = body["items"] ?: return emptyList()
        if (!items.isArray) return null
        return items.values().map { it.toChannel() ?: return null }
    }

    override fun refresh(refreshToken: String): GoogleRefresh {
        val form = mapOf(
            "grant_type" to "refresh_token", "client_id" to settings.clientId, "client_secret" to settings.clientSecret,
            "refresh_token" to refreshToken,
        )
        // 응답이 늦은 만큼 일찍 만료된 것으로 본다
        val asked = Instant.now()
        return when (val answer = ask("토큰 갱신") { http.postForm(endpoints.token, form, timeout) }) {
            Answer.NotSent, Answer.Lost -> GoogleRefresh.Deferred
            is Answer.Refused -> when {
                answer.status !in 400..499 || answer.status == 429 -> GoogleRefresh.Deferred
                answer.code == "invalid_grant" -> GoogleRefresh.Ended
                else -> GoogleRefresh.Rejected
            }
            is Answer.Accepted -> {
                val body = answer.reply.json()
                val accessToken = body?.secret("access_token") ?: return GoogleRefresh.Deferred
                val seconds = body["expires_in"]?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue()
                    ?: return GoogleRefresh.Deferred
                GoogleRefresh.Refreshed(accessToken, asked.plusSeconds(seconds.toLong()), body.secret("refresh_token"))
            }
        }
    }

    /** 200 만 본다. 본문의 모양은 문서에 없다. */
    override fun revoke(refreshToken: String): Boolean =
        ask("승인 취소") { http.postForm(endpoints.revoke, mapOf("token" to refreshToken), timeout) } is Answer.Accepted

    private sealed interface Answer {
        class Accepted(val reply: Reply) : Answer
        class Refused(val status: Int, val code: String?) : Answer
        data object NotSent : Answer
        data object Lost : Answer
    }

    private fun ask(name: String, send: () -> Reply): Answer {
        val reply = try {
            send()
        } catch (e: NotSentException) {
            log.warn("Google 에 요청을 보내지 못했습니다: {} {}", name, e.reason)
            return Answer.NotSent
        } catch (e: LostResponseException) {
            log.warn("Google 의 응답을 받지 못했습니다: {} {}", name, e.reason)
            return Answer.Lost
        } catch (_: InterruptedException) {
            // 서버가 멈추는 중이다. 요청은 이미 나갔을 수 있다
            Thread.currentThread().interrupt()
            return Answer.Lost
        }
        if (reply.status != 200) {
            val code = reply.errorCode()
            log.warn("Google 이 요청을 거절했습니다: {} {} {}", name, reply.status, code ?: "code 없음")
            return Answer.Refused(reply.status, code)
        }
        return Answer.Accepted(reply)
    }

    private fun JsonNode.secret(field: String): String? = text(field)?.takeIf { it.isNotBlank() }

    /** 채널의 이름은 남이 지은 글이라 제어 문자를 빼고 길이를 자른다. */
    private fun JsonNode.toChannel(): YouTubeChannel? {
        val id = text("id")?.takeIf(CHANNEL_ID::matches) ?: return null
        val title = this["snippet"]?.text("title")?.filterNot(Char::isISOControl)?.trim()?.takeCodePoints(TITLE_LENGTH)
        return title?.takeIf { it.isNotBlank() }?.let { YouTubeChannel(id, it) }
    }

    private fun String.takeCodePoints(count: Int): String =
        if (codePointCount(0, length) <= count) this else substring(0, offsetByCodePoints(0, count))

    private companion object {
        val CHANNEL_ID = Regex("UC[0-9A-Za-z_-]{22}")
        const val TITLE_LENGTH = 200
    }
}
