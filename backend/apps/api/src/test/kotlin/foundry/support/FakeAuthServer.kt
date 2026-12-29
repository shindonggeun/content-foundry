package foundry.support

import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import foundry.domainlayer.connection.adapter.out.chatgpt.Endpoints
import foundry.domainlayer.connection.domain.model.IssuedTokens
import tools.jackson.databind.JsonNode
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 127.0.0.1 에서만 도는 가짜 인증 서버와 API. 밖으로 나오면 안 되는 값에는 모두 `canary` 를 넣는다. */
class FakeAuthServer : AutoCloseable {
    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val base = "http://127.0.0.1:${server.address.port}"
    val endpoints = endpoints(base)
    private val issued = AtomicInteger()

    val authorizeRequests = CopyOnWriteArrayList<Map<String, String>>()
    val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
    val revokeRequests = CopyOnWriteArrayList<Map<String, String>>()
    val userAgents = CopyOnWriteArrayList<String>()

    /** `/v1/responses` 가 받은 헤더와 본문. */
    val responseRequests = CopyOnWriteArrayList<Pair<Headers, JsonNode>>()

    /** 받은 요청의 수. 연결을 거절해야 하는 상황에서 0 인지 본다. */
    val requests = AtomicInteger()

    /** 로그인 화면이 콜백에 붙이는 값. */
    @Volatile
    var callback: (Map<String, String>) -> Map<String, String> = { authorize ->
        buildMap {
            put("code", CODE)
            put("state", authorize.getValue("state"))
            if (authorize["client_id"] == "dynamic_agent_client") put("client_id", CLIENT_ID)
        }
    }

    /** null 이면 응답에 넣지 않는다. */
    @Volatile
    var scope: String? = "openid chatgpt.tokens.use.direct"

    @Volatile
    var idToken: (Map<String, Any?>) -> String = { signed("RS256", it) }

    @Volatile
    var claims: (Map<String, Any?>) -> Map<String, Any?> = { it }

    /** 갱신 요청을 받은 뒤의 응답. 요청은 이미 [tokenRequests] 에 있다. */
    @Volatile
    var onRefresh: (HttpExchange) -> Unit = { it.replyTokens() }

    /** 답변 요청을 받은 뒤의 응답. 요청은 이미 [responseRequests] 에 있다. */
    @Volatile
    var onRespond: (HttpExchange) -> Unit = { it.reply(500, "") }

    /** 로그인 교환의 성공 응답을 바꾼다. */
    @Volatile
    var onExchange: (HttpExchange, idToken: String) -> Unit = { exchange, idToken -> exchange.replyTokens(idToken) }

    @Volatile
    var revokeStatus = 200

    @Volatile
    var jwksStatus = 200

    @Volatile
    private var currentRefresh: String? = null

    init {
        server.executor = executor
        on("/discovery") { it.reply(200, """{"issuer":"$base","jwks_uri":"$base/jwks","revocation_endpoint":"$base/revoke"}""") }
        on("/jwks") { it.reply(jwksStatus, JWKS) }
        on("/authorize") { exchange ->
            val query = decodeForm(exchange.requestURI.rawQuery)
            authorizeRequests += query
            val answer = callback(query).entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
            exchange.responseHeaders.add("Location", "${query["redirect_uri"]}?$answer")
            exchange.sendResponseHeaders(302, -1)
        }
        on("/token") { exchange ->
            val form = decodeForm(exchange.requestBody.readBytes().decodeToString())
            tokenRequests += form
            when {
                form["grant_type"] == "authorization_code" -> exchangeCode(exchange, form)
                form["refresh_token"] != currentRefresh || form["client_id"] != CLIENT_ID ->
                    exchange.reply(400, """{"error":{"code":"refresh_token_reused","message":"canary"}}""")
                else -> onRefresh(exchange)
            }
        }
        on("/revoke") { exchange ->
            revokeRequests += decodeForm(exchange.requestBody.readBytes().decodeToString())
            exchange.reply(revokeStatus, "")
        }
        on("/v1/responses") { exchange ->
            responseRequests += exchange.requestHeaders to Contracts.json.readTree(exchange.requestBody.readBytes())
            onRespond(exchange)
        }
        server.start()
    }

    /** 서버가 지금 유효하다고 보는 토큰. 수명은 1시간이다. */
    fun issueTokens(expiresAt: Instant): IssuedTokens {
        val number = issued.incrementAndGet()
        return IssuedTokens("access-canary-$number", "refresh-canary-$number", expiresAt.minusSeconds(3600), expiresAt)
            .also { currentRefresh = it.refresh }
    }

    fun HttpExchange.replyTokens(idToken: String? = null, change: (MutableMap<String, Any?>) -> Unit = {}) {
        val tokens = issueTokens(Instant.EPOCH)
        val body = mutableMapOf<String, Any?>(
            "access_token" to tokens.access, "refresh_token" to tokens.refresh, "token_type" to "Bearer", "expires_in" to 3600,
        )
        scope?.let { body["scope"] = it }
        idToken?.let { body["id_token"] = it }
        change(body)
        reply(200, Contracts.json.writeValueAsString(body))
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }

    private fun exchangeCode(exchange: HttpExchange, form: Map<String, String>) {
        val challenge = BASE64.encodeToString(MessageDigest.getInstance("SHA-256").digest(form["code_verifier"].orEmpty().toByteArray()))
        // 명령과 앱에서 동시에 로그인할 수 있어 마지막 요청이 아닌 같은 로그인의 요청을 찾는다
        val authorize = authorizeRequests.find { it["code_challenge"] == challenge }
        val valid = form["code"] == CODE && form["client_id"] == CLIENT_ID && form["resource"] == endpoints.api &&
            form["redirect_uri"] == authorize?.get("redirect_uri")
        if (authorize == null || !valid) return exchange.reply(400, """{"error":"invalid_request","error_description":"canary"}""")
        val claims = claims(
            mapOf(
                "iss" to endpoints.issuer, "aud" to CLIENT_ID, "sub" to "user-canary", "email" to "canary@example.test",
                "exp" to Instant.now().epochSecond + 600, "nonce" to authorize["nonce"],
            ),
        )
        onExchange(exchange, idToken(claims))
    }

    private fun on(path: String, handle: (HttpExchange) -> Unit) {
        server.createContext(path) { exchange ->
            requests.incrementAndGet()
            exchange.requestHeaders.getFirst("User-Agent")?.let(userAgents::add)
            exchange.use(handle)
        }
    }

    companion object {
        const val CLIENT_ID = "oaiapp_canary"
        const val CODE = "code-canary"
        private val BASE64 = Base64.getUrlEncoder().withoutPadding()
        private val RSA: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        private val EC: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        private val JWKS = jwks()
        private val BROWSER: HttpClient = HttpClient.newHttpClient()

        fun endpoints(base: String) = Endpoints(
            issuer = base,
            authorize = URI("$base/authorize"),
            token = URI("$base/token"),
            discovery = URI("$base/discovery"),
            api = "$base/v1",
            trusts = { it.toString().startsWith("$base/") },
        )

        /** ES256 도 만들 수 있고, 그 밖의 [algorithm] 은 이름만 바꾼 RS256 서명이다. */
        fun signed(algorithm: String, claims: Map<String, Any?>): String {
            val kid = if (algorithm == "ES256") "ec" else "rsa"
            val header = """{"alg":"$algorithm","kid":"$kid"}"""
            val content = listOf(header.toByteArray(), Contracts.json.writeValueAsBytes(claims)).joinToString(".") { BASE64.encodeToString(it) }
            val signer = if (algorithm == "ES256") {
                Signature.getInstance("SHA256withECDSAinP1363Format").apply { initSign(EC.private) }
            } else {
                Signature.getInstance("SHA256withRSA").apply { initSign(RSA.private) }
            }
            signer.update(content.toByteArray())
            return "$content.${BASE64.encodeToString(signer.sign())}"
        }

        fun fetch(uri: URI, method: String = "GET"): HttpResponse<String> =
            BROWSER.send(HttpRequest.newBuilder(uri).method(method, HttpRequest.BodyPublishers.noBody()).build(), BodyHandlers.ofString())

        fun redirect(uri: URI) = URI(fetch(uri).headers().firstValue("Location").get())

        /** 브라우저처럼 리디렉션을 따라가 콜백까지 간다. */
        fun signIn(start: URI) {
            Thread.startVirtualThread { runCatching { fetch(redirect(redirect(start))) } }
        }

        private fun jwks(): String {
            val rsa = RSA.public as RSAPublicKey
            val ec = EC.public as ECPublicKey
            fun encode(number: java.math.BigInteger) = BASE64.encodeToString(number.toByteArray())
            return """{"keys":[
                {"kty":"RSA","kid":"rsa","use":"sig","n":"${encode(rsa.modulus)}","e":"${encode(rsa.publicExponent)}"},
                {"kty":"EC","kid":"ec","crv":"P-256","x":"${encode(ec.w.affineX)}","y":"${encode(ec.w.affineY)}"}]}"""
        }

        private fun decodeForm(raw: String): Map<String, String> = raw.split("&").associate {
            URLDecoder.decode(it.substringBefore("="), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8)
        }
    }
}

fun HttpExchange.reply(status: Int, body: String) {
    val bytes = body.toByteArray()
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) }
}

/** 사건을 하나씩 내보낸다. 응답을 끝내지 않으므로, 이대로 돌아가면 연결이 중간에 끊긴다. */
fun HttpExchange.sendEvents(vararg events: String) {
    responseHeaders.add("Content-Type", "text/event-stream")
    sendResponseHeaders(200, 0)
    events.forEach { event ->
        responseBody.write("event: ignored\r\ndata: $event\r\n\r\n".toByteArray())
        responseBody.flush()
    }
}
