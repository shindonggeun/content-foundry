package foundry.support

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import foundry.domainlayer.connection.adapter.out.youtube.GoogleEndpoints
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private const val UPLOAD_SCOPE = "https://www.googleapis.com/auth/youtube.upload"
private const val READ_SCOPE = "https://www.googleapis.com/auth/youtube.readonly"

typealias GoogleAnswer = (exchange: HttpExchange, reply: () -> Unit) -> Unit

fun youtubeId(): String = "UC" + UUID.randomUUID().toString().replace("-", "").take(22)

/** 127.0.0.1 에서만 도는 가짜 Google 인증 서버와 YouTube API. 밖으로 나오면 안 되는 값에는 모두 `canary` 를 넣는다. */
class FakeGoogleServer : AutoCloseable {
    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    private val base = "http://127.0.0.1:${server.address.port}"
    val endpoints = GoogleEndpoints(
        URI("$base/authorize"), URI("$base/token"), URI("$base/revoke"), URI("$base/channels?part=snippet&mine=true"),
    )
    private val number = AtomicInteger()

    /** 내준 code 와 그 승인 요청. code 는 한 번만 쓸 수 있다. */
    private val codes = ConcurrentHashMap<String, Map<String, String>>()

    /** 지금 갱신할 수 있는 refresh token. */
    private val live: MutableSet<String> = ConcurrentHashMap.newKeySet()

    val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
    val revokeRequests = CopyOnWriteArrayList<Map<String, String>>()
    val requests = AtomicInteger()

    /** 이 서버가 만들었거나 받은 비밀값. */
    val secrets: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 토큰 응답의 `scope`. null 이면 넣지 않는다. */
    @Volatile
    var scope: String? = null

    @Volatile
    var refreshToken: Boolean = true

    /** 갱신할 때도 새 refresh token 을 준다. 앞의 토큰은 계속 쓸 수 있다. */
    @Volatile
    var rotates: Boolean = false

    /** `channels.list` 의 본문. */
    @Volatile
    var channels: String = ""

    /** 요청을 확인한 뒤의 응답. `reply` 를 부르면 성공으로 답하고, 아무것도 하지 않으면 연결이 끊긴다. */
    @Volatile
    var onExchange: GoogleAnswer = { _, reply -> reply() }

    @Volatile
    var onRefresh: GoogleAnswer = { _, reply -> reply() }

    @Volatile
    var onChannels: GoogleAnswer = { _, reply -> reply() }

    @Volatile
    var onRevoke: GoogleAnswer = { _, reply -> reply() }

    init {
        reset()
        server.executor = executor
        on("/authorize") { exchange ->
            val query = decodeForm(exchange.requestURI.rawQuery)
            val code = secret("code")
            codes[code] = query
            exchange.responseHeaders.add("Location", callback(query, mapOf("code" to code)))
            exchange.sendResponseHeaders(302, -1)
        }
        on("/token") { exchange ->
            val form = decodeForm(exchange.requestBody.readBytes().decodeToString())
            tokenRequests += form
            form["code_verifier"]?.let(secrets::add)
            when {
                form["grant_type"] == "refresh_token" -> when {
                    !isClient(form) -> exchange.reply(401, """{"error":"invalid_client","error_description":"canary"}""")
                    form["refresh_token"] !in live -> exchange.reply(400, INVALID_GRANT)
                    else -> onRefresh(exchange) { exchange.replyTokens(withRefresh = rotates) }
                }
                isValid(form, codes.remove(form["code"].orEmpty())) -> onExchange(exchange) { exchange.replyTokens(withRefresh = refreshToken) }
                else -> exchange.reply(400, INVALID_GRANT)
            }
        }
        on("/revoke") { exchange ->
            revokeRequests += decodeForm(exchange.requestBody.readBytes().decodeToString())
            onRevoke(exchange) { live -= revokeRequests.last()["token"].orEmpty(); exchange.reply(200, "") }
        }
        on("/channels") { exchange ->
            val bearer = exchange.requestHeaders.getFirst("Authorization").orEmpty().removePrefix("Bearer ")
            val valid = "access-canary" in bearer && bearer in secrets && exchange.requestURI.rawQuery == "part=snippet&mine=true"
            if (valid) onChannels(exchange) { exchange.reply(200, channels) } else exchange.reply(401, """{"error":{"code":401,"message":"canary $bearer"}}""")
        }
        server.start()
    }

    /** 같은 컨텍스트를 쓰는 다음 테스트를 위해 기록과 응답을 처음으로 돌린다. */
    fun reset() {
        tokenRequests.clear()
        revokeRequests.clear()
        requests.set(0)
        secrets.clear()
        secrets += CLIENT_SECRET
        scope = "$READ_SCOPE $UPLOAD_SCOPE openid"
        refreshToken = true
        rotates = false
        channels = channelList(youtubeId() to "가짜 채널")
        onExchange = { _, reply -> reply() }
        onRefresh = { _, reply -> reply() }
        onChannels = { _, reply -> reply() }
        onRevoke = { _, reply -> reply() }
    }

    /** 사용자가 동의 화면에서 허락하고, 브라우저가 옮겨 갈 주소를 받는다. */
    fun consent(authorizeUrl: String): URI {
        assertEquals("$base/authorize", authorizeUrl.substringBefore('?'))
        val response = BROWSER.send(HttpRequest.newBuilder(URI(authorizeUrl)).build(), BodyHandlers.discarding())
        return URI(response.headers().firstValue("Location").orElseThrow())
    }

    /** 동의 화면이 [answer] 를 붙여 돌려보내는 주소. */
    fun callback(authorize: Map<String, String>, answer: Map<String, String>): String =
        "${authorize["redirect_uri"]}?" + (mapOf("state" to authorize.getValue("state")) + answer).entries
            .joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }

    /** 이 서버에서 갱신할 수 있는 토큰으로 만든다. */
    fun issueRefreshToken(token: String = secret("refresh")): String = token.also(live::add)

    /** 비밀값이 로그와 [places], 연결과 기록을 담는 테이블에 없다. DB 의 bytea 는 16진수로도 찾는다. */
    fun assertSecretsHidden(jdbc: JdbcClient, log: String, vararg places: Pair<String, String>) {
        assertFalse("canary" in log, "로그")
        val tables = listOf("channel_connections", "youtube_oauth_attempts", "audit_log", "idempotent_requests").map { table ->
            table to jdbc.sql("SELECT to_jsonb(t)::text FROM $table t").query { rs, _ -> rs.getString(1) }.list().joinToString("\n")
        }
        for ((place, text) in tables + places + ("로그" to log)) for (secret in secrets) {
            assertFalse(secret in text || secret.toByteArray().toHexString() in text, "$place 에 ${secret.take(12)}")
        }
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }

    private fun secret(name: String) = "$name-canary-${number.incrementAndGet()}-${UUID.randomUUID()}".also(secrets::add)

    private fun isValid(form: Map<String, String>, authorize: Map<String, String>?): Boolean {
        val challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(form["code_verifier"].orEmpty().toByteArray()))
        return authorize != null && form["grant_type"] == "authorization_code" && isClient(form) &&
            form["redirect_uri"] == authorize["redirect_uri"] && challenge == authorize["code_challenge"]
    }

    private fun isClient(form: Map<String, String>) = form["client_id"] == CLIENT_ID && form["client_secret"] == CLIENT_SECRET

    private fun HttpExchange.replyTokens(withRefresh: Boolean) {
        val body = mutableMapOf<String, Any?>("access_token" to secret("access"), "token_type" to "Bearer", "expires_in" to 3599)
        if (withRefresh) body["refresh_token"] = issueRefreshToken()
        scope?.let { body["scope"] = it }
        reply(200, Contracts.json.writeValueAsString(body))
    }

    private fun on(path: String, handle: (HttpExchange) -> Unit) {
        server.createContext(path) { exchange ->
            requests.incrementAndGet()
            exchange.use(handle)
        }
    }

    companion object {
        const val CLIENT_ID = "client-canary"
        const val CLIENT_SECRET = "client-secret-canary"
        const val REDIRECT_URI = "http://127.0.0.1:3000/api/v1/oauth/google/callback"
        const val INVALID_GRANT = """{"error":"invalid_grant","error_description":"canary"}"""
        private val BROWSER: HttpClient = HttpClient.newHttpClient()

        fun channelList(vararg channels: Pair<String, String>): String = Contracts.json.writeValueAsString(
            mapOf("items" to channels.map { (id, title) -> mapOf("id" to id, "snippet" to mapOf("title" to title)) }),
        )

        fun decodeForm(raw: String): Map<String, String> = raw.split("&").associate {
            URLDecoder.decode(it.substringBefore("="), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8)
        }
    }
}

/** 실제 Google 대신 가짜 서버를 쓴다. `ChatGptTestBeans` 와 같이 테스트가 띄우는 모든 API 에 적용된다. */
@Configuration(proxyBeanMethods = false)
@Profile("api")
class GoogleTestBeans {
    @Bean
    fun fakeGoogleServer() = FakeGoogleServer()

    @Bean
    @Primary
    fun fakeGoogleEndpoints(server: FakeGoogleServer): GoogleEndpoints = server.endpoints
}

/** YouTube 연결을 켜는 설정. 토큰 키는 실행할 때마다 새로 만든다. */
class YouTubeSettings : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(context: ConfigurableApplicationContext) {
        TestPropertyValues.of(ON).applyTo(context)
    }

    companion object {
        val TOKEN_KEY = randomMfaKey()
        val ON = listOf(
            "YOUTUBE_OAUTH_CLIENT_ID=${FakeGoogleServer.CLIENT_ID}", "YOUTUBE_OAUTH_CLIENT_SECRET=${FakeGoogleServer.CLIENT_SECRET}",
            "YOUTUBE_OAUTH_REDIRECT_URI=${FakeGoogleServer.REDIRECT_URI}", "YOUTUBE_TOKEN_ENCRYPTION_KEY=$TOKEN_KEY",
        )
    }
}
