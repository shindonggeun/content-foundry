package foundry.spike.chatgptplan

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.JsonNode
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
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

/** 127.0.0.1 에서만 도는 가짜 인증 서버와 API. 출력에 나오면 안 되는 값에는 모두 `canary` 를 넣는다. */
class FakeOpenAi : AutoCloseable {
    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    private val base = "http://127.0.0.1:${server.address.port}"
    private val issued = AtomicInteger()

    val endpoints = Endpoints(
        issuer = base,
        authorize = URI("$base/authorize"),
        token = URI("$base/token"),
        discovery = URI("$base/discovery"),
        api = "$base/v1",
        trusts = { it.toString().startsWith("$base/") },
    )

    val authorizeRequests = CopyOnWriteArrayList<Map<String, String>>()
    val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
    val revokeRequests = CopyOnWriteArrayList<Map<String, String>>()
    val responseRequests = CopyOnWriteArrayList<JsonNode>()
    val modelRequests = AtomicInteger()

    /** 로그인 화면이 콜백에 붙이는 값. */
    var callback: (Map<String, String>) -> Map<String, String> = { authorize ->
        buildMap {
            put("code", CODE)
            put("state", authorize.getValue("state"))
            put("scope", authorize.getValue("scope"))
            if (authorize["client_id"] == DYNAMIC_CLIENT) put("client_id", CLIENT_ID)
        }
    }
    var scope = "openid $PLAN_SCOPE"
    var tokenType = "Bearer"
    var idToken: (Map<String, Any?>) -> String = { signed("RS256", it) }
    var claims: (Map<String, Any?>) -> Map<String, Any?> = { it }
    var refreshError: Pair<Int, String>? = null
    var revokeStatus = 200
    var modelsBody = """{"models":[
        {"slug":"hidden-model","display_name":"Hidden","visibility":"hide"},
        {"slug":"plan-model","display_name":"Plan Model","visibility":"list"},
        {"slug":"other-model","display_name":"Other Model","visibility":"list"}]}"""
    var respond: (HttpExchange, JsonNode) -> Unit = { exchange, _ -> exchange.events(delta(TEXT), COMPLETED) }

    private var currentRefresh: String? = null

    init {
        server.executor = executor
        on("/discovery") { it.reply(200, """{"issuer":"$base","jwks_uri":"$base/jwks","revocation_endpoint":"$base/revoke"}""") }
        on("/jwks") { it.reply(200, JWKS) }
        on("/authorize") { exchange ->
            val query = decodeForm(exchange.requestURI.rawQuery)
            authorizeRequests += query
            exchange.responseHeaders.add("Location", "${query["redirect_uri"]}?${formEncode(callback(query))}")
            exchange.sendResponseHeaders(302, -1)
        }
        on("/token") { exchange ->
            val form = decodeForm(exchange.requestBody.readBytes().decodeToString())
            tokenRequests += form
            if (form["grant_type"] == "authorization_code") exchangeCode(exchange, form) else refresh(exchange, form)
        }
        on("/revoke") { exchange ->
            revokeRequests += decodeForm(exchange.requestBody.readBytes().decodeToString())
            exchange.reply(revokeStatus, "")
        }
        on("/v1/models") { exchange ->
            modelRequests.incrementAndGet()
            if (exchange.authorized()) exchange.reply(200, modelsBody)
        }
        on("/v1/responses") { exchange ->
            val body = json.readTree(exchange.requestBody.readBytes())
            responseRequests.add(body)
            if (exchange.authorized()) respond(exchange, body)
        }
        server.start()
    }

    /** 저장된 연결을 만들 때 쓰는, 서버가 유효하다고 보는 토큰. */
    fun issueTokens(expiresAt: Instant, planAllowed: Boolean = true): Tokens {
        val number = issued.incrementAndGet()
        return Tokens("access-canary-$number", "refresh-canary-$number", expiresAt, planAllowed).also { currentRefresh = it.refresh }
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }

    private fun exchangeCode(exchange: HttpExchange, form: Map<String, String>) {
        val authorize = authorizeRequests.last()
        val challenge = BASE64.encodeToString(MessageDigest.getInstance("SHA-256").digest(form["code_verifier"].orEmpty().toByteArray()))
        val valid = form["code"] == CODE && form["client_id"] == CLIENT_ID && form["resource"] == endpoints.api &&
            form["redirect_uri"] == authorize["redirect_uri"] && challenge == authorize["code_challenge"]
        if (!valid) return exchange.reply(400, """{"error":"invalid_request","error_description":"canary"}""")
        val claims = claims(
            mapOf(
                "iss" to endpoints.issuer, "aud" to CLIENT_ID, "sub" to "user-canary", "email" to "canary@example.test",
                "exp" to Instant.now().epochSecond + 600, "nonce" to authorize["nonce"],
            ),
        )
        exchange.replyTokens(idToken(claims))
    }

    private fun refresh(exchange: HttpExchange, form: Map<String, String>) {
        refreshError?.let { (status, code) -> return exchange.reply(status, """{"error":"$code","error_description":"canary"}""") }
        if (form["refresh_token"] != currentRefresh || form["client_id"] != CLIENT_ID) {
            return exchange.reply(400, """{"error":{"code":"refresh_token_reused","message":"canary"}}""")
        }
        exchange.replyTokens(null)
    }

    private fun HttpExchange.replyTokens(idToken: String?) {
        val tokens = issueTokens(Instant.now())
        val body = json.createObjectNode().put("access_token", tokens.access).put("refresh_token", tokens.refresh)
            .put("token_type", tokenType).put("expires_in", 3600).put("scope", scope).put("earliest_refresh_at", 1_800_000_000)
        idToken?.let { body.put("id_token", it) }
        reply(200, body.toString())
    }

    private fun HttpExchange.authorized(): Boolean {
        val expected = "Bearer access-canary-${issued.get()}"
        if (requestHeaders.getFirst("Authorization") == expected) return true
        reply(401, """{"error":{"code":"invalid_token","message":"canary"}}""")
        return false
    }

    private fun on(path: String, handle: (HttpExchange) -> Unit) {
        server.createContext(path) { exchange -> exchange.use(handle) }
    }

    companion object {
        const val CLIENT_ID = "oaiapp_canary"
        const val CODE = "code-canary"
        const val TEXT = "생성된 글 canary"
        const val COMPLETED = """{"type":"response.completed","response":{"status":"completed","output":[]}}"""
        private val BASE64 = Base64.getUrlEncoder().withoutPadding()
        private val RSA: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        private val EC: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val JWKS = jwks()

        fun delta(text: String): String =
            json.createObjectNode().put("type", "response.output_text.delta").put("delta", text).toString()

        /** ES256 도 만들 수 있고, 그 밖의 [algorithm] 은 이름만 바꾼 RS256 서명이다. */
        fun signed(algorithm: String, claims: Map<String, Any?>): String {
            val kid = if (algorithm == "ES256") "ec" else "rsa"
            val header = """{"alg":"$algorithm","kid":"$kid"}"""
            val content = listOf(header.toByteArray(), json.writeValueAsBytes(claims)).joinToString(".") { BASE64.encodeToString(it) }
            val signer = if (algorithm == "ES256") {
                Signature.getInstance("SHA256withECDSAinP1363Format").apply { initSign(EC.private) }
            } else {
                Signature.getInstance("SHA256withRSA").apply { initSign(RSA.private) }
            }
            signer.update(content.toByteArray())
            return "$content.${BASE64.encodeToString(signer.sign())}"
        }

        private fun jwks(): String {
            val rsa = RSA.public as RSAPublicKey
            val ec = EC.public as ECPublicKey
            fun encode(number: java.math.BigInteger) = BASE64.encodeToString(number.toByteArray())
            return """{"keys":[
                {"kty":"RSA","kid":"rsa","use":"sig","n":"${encode(rsa.modulus)}","e":"${encode(rsa.publicExponent)}"},
                {"kty":"EC","kid":"ec","crv":"P-256","x":"${encode(ec.w.affineX)}","y":"${encode(ec.w.affineY)}"}]}"""
        }
    }
}

fun HttpExchange.reply(status: Int, body: String) {
    val bytes = body.toByteArray()
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) }
}

/** 스트림을 열고 이벤트를 보낸다. 본문은 닫지 않는다. [length] 보다 적게 보내고 끝내면 연결이 끊긴 것처럼 보인다. */
fun HttpExchange.sendEvents(vararg events: String, length: Long = 0) {
    responseHeaders.add("Content-Type", "text/event-stream")
    sendResponseHeaders(200, length)
    events.forEach { event ->
        responseBody.write("event: message\ndata: $event\n\n".toByteArray())
        responseBody.flush()
    }
}

fun HttpExchange.events(vararg events: String) {
    sendEvents(*events)
    responseBody.close()
}

fun decodeForm(raw: String): Map<String, String> = raw.split("&").associate {
    URLDecoder.decode(it.substringBefore("="), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8)
}
