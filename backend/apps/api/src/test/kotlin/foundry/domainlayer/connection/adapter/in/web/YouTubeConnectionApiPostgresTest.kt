package foundry.domainlayer.connection.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.connection.domain.model.YouTubeSignInResult
import foundry.global.hash.sha256Hex
import foundry.support.Contracts
import foundry.support.FakeGoogleServer
import foundry.support.FakeGoogleServer.Companion.channelList
import foundry.support.GoogleAnswer
import foundry.support.PostgresApiTest
import foundry.support.PostgresSettings
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.YouTubeSettings
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.newChannel
import foundry.support.randomMfaKey
import foundry.support.reply
import foundry.support.request
import foundry.support.startApi
import foundry.support.whileFailing
import foundry.support.youtubeId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.TestPropertySource
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** P3-63. 실제 PostgreSQL 과 가짜 Google 로 연결, 확인, 해제를 한다. 테스트마다 끝에서 비밀값이 새지 않았는지 본다. */
@PostgresApiTest
@ContextConfiguration(initializers = [PostgresSettings::class, YouTubeSettings::class])
@TestPropertySource(properties = ["logging.level.foundry=DEBUG"])
@ExtendWith(OutputCaptureExtension::class)
class YouTubeConnectionApiPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val google: FakeGoogleServer,
    private val passwords: PasswordHasher,
    @param:LocalServerPort private val port: Int,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    /** 로그인 주소를 주는 응답을 뺀 모든 응답. */
    private val answers = CopyOnWriteArrayList<HttpResponse<String>>()

    @BeforeEach
    fun connectable() {
        google.reset()
        google.secrets += YouTubeSettings.TOKEN_KEY
        session = owner.openSession(port)
        channel = newChannel(port, session)
        verifyMfaRecently(owner)
    }

    /** 승인을 시작한 응답의 주소에만 `state` 가 있고, 그 밖의 어디에도 비밀값이 없다. DB 의 bytea 는 16진수로도 찾는다. */
    @AfterEach
    fun `nothing leaks`(output: CapturedOutput) {
        val places = mapOf(
            "log" to output.all,
            "answers" to answers.joinToString("\n") { "${it.headers().map()} ${it.body()}" },
        ) + listOf("channel_connections", "youtube_oauth_attempts", "audit_log", "idempotent_requests").associateWith { table ->
            jdbc.sql("SELECT to_jsonb(t)::text FROM $table t").query(String::class.java).list().joinToString("\n")
        }
        assertTrue("canary" !in places.getValue("log"))
        for ((place, text) in places) for (secret in google.secrets) {
            assertFalse(secret in text || secret.toByteArray().toHexString() in text, "$place 에 ${secret.take(12)}")
        }
    }

    @Test
    fun `owner connects, confirms and disconnects a channel`() {
        assertView(get(), "DISCONNECTED", available = true)
        val youtube = youtubeId()
        google.channels = channelList(youtube to "과학 채널")

        val started = start()
        assertTrue(Instant.parse(started["expiresAt"].asString()) in Instant.now().plusSeconds(540)..Instant.now().plusSeconds(660))
        val asked = FakeGoogleServer.decodeForm(URI(started["authorizeUrl"].asString()).rawQuery)
        assertEquals(
            mapOf(
                "response_type" to "code", "client_id" to FakeGoogleServer.CLIENT_ID, "redirect_uri" to FakeGoogleServer.REDIRECT_URI,
                "scope" to "https://www.googleapis.com/auth/youtube.upload https://www.googleapis.com/auth/youtube.readonly",
                "code_challenge_method" to "S256", "access_type" to "offline", "prompt" to "consent",
            ),
            asked - "state" - "code_challenge",
        )
        assertLanding("pending", callback(started))

        val pending = assertView(get(), "PENDING", youtube, "과학 채널")
        assertView(confirm(pending), "CONNECTED", youtube, "과학 채널")
        // 응답을 잃고 다시 보내도 같다
        assertEquals(get().body(), confirm(pending).body())

        val ended = assertView(disconnect(), "DISCONNECTED", youtube, "과학 채널")
        assertEquals("CONFIRMED", ended["remoteRevocation"].asString())
        assertTrue(google.revokeRequests.single().getValue("token").startsWith("refresh-canary"))
        assertEquals(ended, assertView(disconnect(), "DISCONNECTED", youtube, "과학 채널"))
        assertEquals(1, google.revokeRequests.size)
        assertEquals(1, jdbc.count("channel_connections WHERE channel_id = ? AND num_nonnulls(refresh_token_ciphertext, key_id) = 0", channel))
        assertEquals(
            listOf("YOUTUBE_AUTHORIZED", "YOUTUBE_CONFIRMED", "YOUTUBE_DISCONNECTED", "YOUTUBE_REVOCATION_CONFIRMED"), audit(),
        )
    }

    @Test
    fun `only the owner of the channel changes the connection`() {
        val pending = authorized()
        val requests = google.requests.get()
        val writes = listOf<(TestSession?, UUID) -> HttpResponse<String>>(
            { who, id -> call("POST", id, who) },
            { who, id -> call("PUT", id, who, "/confirmation", body(pending)) },
            { who, id -> call("DELETE", id, who) },
        )
        for (role in listOf("VIEWER", "EDITOR", "REVIEWER")) {
            val member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }
            val memberSession = member.openSession(port)
            verifyMfaRecently(member)
            assertEquals(pending["connectionId"], view(call("GET", channel, memberSession))["connectionId"])
            writes.forEach { assertError(403, "CHANNEL_ACCESS_DENIED", it(memberSession, channel)) }
        }
        // 다른 채널의 OWNER 이자 관리자도 이 채널이 있는지조차 모른다
        val other = jdbc.addUser(passwords, admin = true)
        val otherSession = other.openSession(port)
        val otherChannel = newChannel(port, otherSession)
        verifyMfaRecently(other)
        assertError(404, "RESOURCE_NOT_FOUND", call("GET", channel, otherSession))
        writes.forEach { assertError(404, "RESOURCE_NOT_FOUND", it(otherSession, channel)) }
        assertError(409, "VERSION_CONFLICT", call("PUT", otherChannel, otherSession, "/confirmation", body(pending)))
        assertView(call("GET", otherChannel, otherSession), "DISCONNECTED")

        val noCsrf = TestSession(session.cookie, "wrong")
        writes.forEach { assertError(403, "CSRF_TOKEN_INVALID", it(noCsrf, channel)) }
        writes.forEach { assertError(401, "AUTHENTICATION_REQUIRED", it(null, channel)) }
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() - INTERVAL '11 minutes' WHERE user_id = ?").param(owner.id).update()
        writes.forEach { assertError(403, "RECENT_MFA_REQUIRED", it(session, channel)) }

        assertView(get(), "PENDING", pending["youtubeChannelId"].asString())
        assertEquals(requests, google.requests.get())
    }

    @Test
    fun `state works once, only in the session that started, and expires`() {
        val started = start()
        val location = google.consent(started["authorizeUrl"].asString())
        val state = FakeGoogleServer.decodeForm(location.rawQuery).getValue("state")
        val otherSession = owner.openSession(port)
        verifyMfaRecently(owner)
        val other = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "OWNER") }.openSession(port)
        assertLost(come(location, otherSession))
        assertLost(come(location, other))
        assertLost(come(URI("$location".replace(state, "x".repeat(43)))))
        assertLost(come(URI("$location".substringBefore('?'))))
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", location.rawPath + "?" + location.rawQuery).also(answers::add))
        assertEquals(0, google.tokenRequests.size)
        // 다른 세션이 먼저 물어도 쓰이지 않는다
        assertLanding("pending", come(location))
        assertLost(come(location))
        assertEquals(1, google.tokenRequests.size)

        val late = google.consent(start()["authorizeUrl"].asString())
        jdbc.sql("UPDATE youtube_oauth_attempts SET created_at = now() - INTERVAL '11 minutes', expires_at = now() WHERE channel_id = ?")
            .param(channel).update()
        assertLost(come(late))
        // 다시 시작하면 앞의 승인은 쓸 수 없다
        val first = google.consent(start()["authorizeUrl"].asString())
        val second = google.consent(start()["authorizeUrl"].asString())
        assertLost(come(first))
        assertLanding("pending", come(second))
    }

    @Test
    fun `callback that arrives eight times at once exchanges the code once`() {
        val location = google.consent(start()["authorizeUrl"].asString())
        val landed = concurrently(8) { come(location).headers().firstValue("Location").get() }
        assertEquals(1, landed.count { it == "/channels/settings?id=$channel&youtube=pending" }, "$landed")
        assertEquals(7, landed.count { it == "/channels?youtube=failed" }, "$landed")
        assertEquals(1, google.tokenRequests.size)
        assertEquals(1, jdbc.count("channel_connections WHERE channel_id = ?", channel))
    }

    /** [remains] 는 Google 에 승인이 남았을 수 있어 감사 기록에 적는지다. */
    class Failure(val name: String, val code: String, val remains: Boolean, val prepare: FakeGoogleServer.() -> Unit) {
        override fun toString() = name
    }

    @ParameterizedTest
    @MethodSource("failures")
    fun `authorization that cannot be used leaves nothing behind`(failure: Failure) {
        val before = authorized()
        val location = google.consent(start()["authorizeUrl"].asString())
        failure.prepare(google)
        assertLanding(failure.code, come(location))
        // 앞의 승인은 그대로이고, 같은 계정의 다른 연결까지 끊을 수 있어 취소를 요청하지 않는다
        assertEquals(before, view(get()))
        assertEquals(0, google.revokeRequests.size)
        val details = jdbc.sql(
            "SELECT safe_details::text FROM audit_log WHERE channel_id = ? AND action = 'YOUTUBE_AUTHORIZATION_UNUSED'",
        ).param(channel).query(String::class.java).list().map(Contracts.json::readTree)
        val expected = mapOf("result" to failure.code, "remoteGrant" to "MAY_REMAIN")
        assertEquals(if (failure.remains) listOf(expected) else emptyList(), details.map { row -> row.properties().associate { it.key to it.value.asString() } })
        // 교환은 결과를 모를 때도 다시 보내지 않는다
        assertEquals(2, google.tokenRequests.size)
        assertLost(come(location))
    }

    @Test
    fun `error from google becomes a fixed code`() {
        val answers = mapOf("access_denied" to "denied", "invalid_scope" to "failed", "evil&youtube=pending#canary" to "failed", "" to "failed")
        for ((error, result) in answers) {
            val authorize = FakeGoogleServer.decodeForm(URI(start()["authorizeUrl"].asString()).rawQuery)
            // code 가 함께 와도 쓰지 않는다
            assertLanding(result, come(URI(google.callback(authorize, mapOf("error" to error, "code" to "code-canary")))))
        }
        val authorize = FakeGoogleServer.decodeForm(URI(start()["authorizeUrl"].asString()).rawQuery)
        assertLanding("failed", come(URI(google.callback(authorize, emptyMap()))))
        assertEquals(0, google.tokenRequests.size)
        assertEquals(emptyList<String>(), audit())
    }

    /** S3 의 화면이 이 표를 그대로 옮긴다. */
    @Test
    fun `every result code is explained in the contract`() {
        val section = Contracts.dir.resolve("../docs/contracts.md").readText()
            .substringAfter("| `youtube` |").substringBefore("\n\n")
        val documented = Regex("(?m)^\\| `([a-z_]+)` \\|").findAll(section).map { it.groupValues[1] }.toList()
        assertEquals(YouTubeSignInResult.entries.map { it.code }, documented)
    }

    @Test
    fun `channel title is cleaned before it is shown`() {
        google.channels = channelList(youtubeId() to "\u0000 채\n널\u001b[31m " + "\uD83D\uDE00".repeat(300))
        assertLanding("pending", callback(start()))
        val title = view(get())["youtubeChannelTitle"].asString()
        assertTrue(title.startsWith("채널[31m \uD83D\uDE00"), title)
        assertEquals(200, title.codePointCount(0, title.length))
    }

    @Test
    fun `confirmation must name the authorization and the channel that were seen`() {
        val first = authorized()
        val second = authorized()
        assertNotEquals(first["connectionId"], second["connectionId"])
        listOf(first, change(second, "connectionId", "${UUID.randomUUID()}"), change(second, "youtubeChannelId", youtubeId()))
            .forEach { assertError(409, "VERSION_CONFLICT", confirm(it)) }
        assertError(400, "VALIDATION_FAILED", confirm(change(second, "youtubeChannelId", "UC1")), "/youtubeChannelId")
        assertError(400, "VALIDATION_FAILED", call("PUT", channel, session, "/confirmation", "{}"), "/connectionId", "/youtubeChannelId")
        assertView(get(), "PENDING")
        // 두 번 눌러도 기록은 하나다
        concurrently(4) { assertView(confirm(second), "CONNECTED") }
        assertEquals(1, audit().count { it == "YOUTUBE_CONFIRMED" })
        disconnect()
        assertError(409, "VERSION_CONFLICT", confirm(second))
    }

    @Test
    fun `connected channel is replaced only after disconnecting and confirming again`() {
        val first = connected()
        assertError(422, "UNPROCESSABLE_REQUEST", call("POST", channel, session), "/connection")
        val other = youtubeId()
        disconnect()
        google.channels = channelList(other to "다른 채널")
        val changed = authorized()
        assertEquals(listOf(other, first["youtubeChannelId"].asString()), listOf("youtubeChannelId", "previousYoutubeChannelId").map { changed[it].asString() })
        assertTrue(assertView(confirm(changed), "CONNECTED", other)["previousYoutubeChannelId"].isNull)

        disconnect()
        assertTrue(authorized()["previousYoutubeChannelId"].isNull)
    }

    @Test
    fun `late authorization does not replace a confirmed connection`() {
        val late = google.consent(start()["authorizeUrl"].asString())
        // 같은 채널의 다른 OWNER 가 먼저 마쳤다
        val other = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "OWNER") }
        val otherSession = other.openSession(port)
        verifyMfaRecently(other)
        val started = Contracts.json.readTree(call("POST", channel, otherSession, keep = false).body())
        assertLanding("pending", come(google.consent(started["authorizeUrl"].asString()), otherSession))
        val connected = assertView(call("PUT", channel, otherSession, "/confirmation", body(view(get()))), "CONNECTED")

        google.channels = channelList(youtubeId() to "늦은 채널")
        assertLanding("already_connected", come(late))
        assertEquals(connected, view(get()))
    }

    @Test
    fun `youtube channel serves one content channel at a time`() {
        val youtube = authorized()["youtubeChannelId"].asString()
        val used = channel
        channel = newChannel(port, session)
        google.channels = channelList(youtube to "이미 쓰는 채널")
        assertLanding("channel_in_use", callback(start()))
        assertView(get(), "DISCONNECTED")
        assertEquals(0, google.revokeRequests.size)
        assertEquals("PENDING", view(call("GET", used, session))["status"].asString())
        call("DELETE", used, session)
        assertLanding("pending", callback(start()))
    }

    @Test
    fun `disconnecting removes the token whatever google answers`(output: CapturedOutput) {
        val answers = mapOf<String, GoogleAnswer>(
            "거절" to { exchange, _ -> exchange.reply(400, """{"error":"invalid_token","error_description":"canary"}""") },
            "장애" to { exchange, _ -> exchange.reply(503, "") },
            "유실" to { _, _ -> },
        )
        for ((name, answer) in answers) {
            connected()
            google.onRevoke = answer
            assertEquals("UNCONFIRMED", assertView(disconnect(), "DISCONNECTED")["remoteRevocation"].asString(), name)
        }
        assertEquals(answers.size, google.revokeRequests.size)
        // 이 줄이 보여야 비밀값이 로그에 없다는 확인도 뜻이 있다
        assertTrue("Google 이 요청을 거절했습니다: 승인 취소 400 invalid_token" in output.all)
        assertFalse("YOUTUBE_REVOCATION_CONFIRMED" in audit())
        assertEquals(1, jdbc.count("channel_connections WHERE channel_id = ? AND refresh_token_ciphertext IS NULL", channel))
    }

    @Test
    fun `token that cannot be opened is not confirmed and not sent`() {
        val pending = authorized()
        val broken = "UPDATE channel_connections SET refresh_token_ciphertext = set_byte(refresh_token_ciphertext, 20, " +
            "get_byte(refresh_token_ciphertext, 20) # 1) WHERE channel_id = ?"
        jdbc.sql(broken).param(channel).update()
        assertError(422, "UNPROCESSABLE_REQUEST", confirm(pending), "/youtube")
        assertView(get(), "PENDING")
        assertEquals("UNCONFIRMED", assertView(disconnect(), "DISCONNECTED")["remoteRevocation"].asString())
        assertEquals(0, google.revokeRequests.size)
    }

    @Test
    fun `without settings only reading and disconnecting work`() {
        val pending = authorized()
        val late = google.consent(start()["authorizeUrl"].asString())
        startApi { api ->
            val off = api.apiPort
            assertView(call("GET", channel, session, at = off), "PENDING", available = false)
            assertError(422, "UNPROCESSABLE_REQUEST", call("POST", channel, session, at = off), "/youtube")
            assertError(422, "UNPROCESSABLE_REQUEST", call("PUT", channel, session, "/confirmation", body(pending), at = off), "/youtube")
            assertLanding("failed", come(late, at = off))
            val ended = assertView(call("DELETE", channel, session, at = off), "DISCONNECTED", available = false)
            assertEquals("UNCONFIRMED", ended["remoteRevocation"].asString())
            assertEquals(0, api.getBean(FakeGoogleServer::class.java).requests.get())
        }
        assertEquals(1, jdbc.count("channel_connections WHERE channel_id = ? AND refresh_token_ciphertext IS NULL", channel))
    }

    @Test
    fun `key can be replaced while a connection exists`() {
        val pending = authorized()
        val key = randomMfaKey().also(google.secrets::add)
        startApi(*(YouTubeSettings.ON + "YOUTUBE_TOKEN_ENCRYPTION_KEY=$key").toTypedArray()) { api ->
            assertError(422, "UNPROCESSABLE_REQUEST", call("PUT", channel, session, "/confirmation", body(pending), at = api.apiPort), "/youtube")
        }
        val next = YouTubeSettings.ON + listOf("YOUTUBE_TOKEN_ENCRYPTION_KEY=$key", "YOUTUBE_TOKEN_PREVIOUS_KEYS=${YouTubeSettings.TOKEN_KEY}")
        startApi(*next.toTypedArray()) { api ->
            assertView(call("PUT", channel, session, "/confirmation", body(pending), at = api.apiPort), "CONNECTED")
            assertView(call("DELETE", channel, session, at = api.apiPort), "DISCONNECTED")
            assertTrue(api.getBean(FakeGoogleServer::class.java).revokeRequests.single().getValue("token") in google.secrets)
        }
    }

    @Test
    fun `archived channel can only be read and disconnected`() {
        val pending = authorized()
        val location = google.consent(start()["authorizeUrl"].asString())
        jdbc.sql("UPDATE channels SET archived_at = now() WHERE id = ?").param(channel).update()
        assertError(409, "CONTENT_STATE_CONFLICT", call("POST", channel, session))
        assertError(409, "CONTENT_STATE_CONFLICT", confirm(pending))
        val exchanges = google.tokenRequests.size
        assertLanding("failed", come(location))
        assertEquals(exchanges, google.tokenRequests.size)
        assertView(get(), "PENDING")
        assertView(disconnect(), "DISCONNECTED")
    }

    @Test
    fun `role is checked again when the browser comes back and when saving`() {
        fun demote(role: String) = jdbc.sql("UPDATE channel_members SET role = ? WHERE channel_id = ? AND user_id = ?")
            .params(role, channel, owner.id).update()

        val early = google.consent(start()["authorizeUrl"].asString())
        demote("EDITOR")
        assertLanding("failed", come(early))
        assertEquals(0, google.tokenRequests.size)

        demote("OWNER")
        val late = google.consent(start()["authorizeUrl"].asString())
        google.onChannels = { _, reply -> demote("EDITOR"); reply() }
        assertLanding("failed", come(late))
        assertEquals(0, jdbc.count("channel_connections WHERE channel_id = ?", channel))
        assertEquals(listOf("YOUTUBE_AUTHORIZATION_UNUSED"), audit())
    }

    @Test
    fun `authorization is not kept when its audit record fails`() {
        val location = google.consent(start()["authorizeUrl"].asString())
        val failing = "NEW.channel_id = '$channel' AND NEW.action = 'YOUTUBE_AUTHORIZED'"
        assertLanding("failed", jdbc.whileFailing("INSERT", "audit_log", failing) { come(location) })
        assertView(get(), "DISCONNECTED")
        assertEquals(listOf("YOUTUBE_AUTHORIZATION_UNUSED"), audit())
    }

    private fun call(
        method: String, id: UUID, who: TestSession?, path: String = "", body: String? = null, at: Int = port, keep: Boolean = true,
    ): HttpResponse<String> =
        request(at, method, "/api/v1/channels/$id/connections/youtube$path", *(who?.headers ?: emptyArray()), body = body)
            .also { if (keep) answers += it }

    private fun get() = call("GET", channel, session)

    private fun disconnect() = call("DELETE", channel, session)

    private fun confirm(seen: JsonNode) = call("PUT", channel, session, "/confirmation", body(seen))

    private fun body(seen: JsonNode): String =
        Contracts.json.writeValueAsString(listOf("connectionId", "youtubeChannelId").associateWith { seen[it].asString() })

    private fun change(seen: JsonNode, field: String, value: String): JsonNode =
        Contracts.json.readTree(Contracts.json.writeValueAsString(seen.properties().associate { it.key to it.value } + (field to value)))

    /** 이 응답에만 `state` 가 있으므로 [answers] 에 넣지 않는다. 대신 어디에도 없어야 할 값으로 적어 둔다. */
    private fun start(): JsonNode {
        val response = call("POST", channel, session, keep = false)
        assertEquals(200, response.statusCode(), response.body())
        val started = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("YouTubeSignIn"), started))
        google.secrets += FakeGoogleServer.decodeForm(URI(started["authorizeUrl"].asString()).rawQuery).getValue("state")
        return started
    }

    private fun callback(started: JsonNode) = come(google.consent(started["authorizeUrl"].asString()))

    /** 브라우저가 [location] 으로 옮겨 간다. 가짜 Google 이 준 주소의 경로와 쿼리만 쓴다. */
    private fun come(location: URI, who: TestSession = session, at: Int = port): HttpResponse<String> =
        request(at, "GET", location.rawPath + location.rawQuery?.let { "?$it" }.orEmpty(), "Cookie", who.cookie).also(answers::add)

    /** 새 승인을 받은 상태. */
    private fun authorized(): JsonNode {
        assertLanding("pending", callback(start()))
        return assertView(get(), "PENDING")
    }

    private fun connected(): JsonNode = assertView(confirm(authorized()), "CONNECTED")

    private fun assertLanding(result: String, response: HttpResponse<String>) =
        assertMoved("/channels/settings?id=$channel&youtube=$result", response)

    /** 시작한 승인을 찾지 못했다. */
    private fun assertLost(response: HttpResponse<String>) = assertMoved("/channels?youtube=failed", response)

    private fun assertMoved(location: String, response: HttpResponse<String>) {
        assertEquals(303, response.statusCode(), response.body())
        assertEquals("", response.body())
        assertEquals(listOf(location), response.headers().allValues("Location"))
        assertEquals(listOf("no-referrer"), response.headers().allValues("Referrer-Policy"))
        assertTrue("no-store" in response.headers().firstValue("Cache-Control").orElse(""))
    }

    private fun view(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        val view = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("YouTubeConnection"), view))
        return view
    }

    private fun assertView(
        response: HttpResponse<String>, status: String, youtube: String? = null, title: String? = null, available: Boolean = true,
    ): JsonNode {
        val view = view(response)
        assertEquals(status, view["status"].asString())
        assertEquals(available, view["available"].asBoolean())
        youtube?.let { assertEquals(it, view["youtubeChannelId"].asString()) }
        title?.let { assertEquals(it, view["youtubeChannelTitle"].asString()) }
        return view
    }

    private fun audit(): List<String> = jdbc.sql(
        "SELECT action FROM audit_log WHERE channel_id = ? AND action LIKE 'YOUTUBE%' ORDER BY created_at, action",
    ).param(channel).query { rs, _ -> rs.getString(1) }.list()

    private fun verifyMfaRecently(user: TestUser) {
        jdbc.sql(
            "INSERT INTO user_mfa (user_id, key_id, secret_ciphertext, enabled_at) VALUES (?, '0123456789abcdef', ?, now()) " +
                "ON CONFLICT DO NOTHING",
        ).params(user.id, ByteArray(48)).update()
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() WHERE user_id = ?").param(user.id).update()
    }

    companion object {
        private const val UPLOAD = "https://www.googleapis.com/auth/youtube.upload"
        private const val READ = "https://www.googleapis.com/auth/youtube.readonly"

        @JvmStatic
        fun failures() = listOf(
            Failure("교환을 거절함", "failed", remains = false) { onExchange = { it, _ -> it.reply(400, FakeGoogleServer.INVALID_GRANT) } },
            Failure("교환 중 장애", "unknown", remains = true) { onExchange = { it, _ -> it.reply(503, """{"error":"server_error","error_description":"canary"}""") } },
            Failure("교환의 응답을 잃음", "unknown", remains = true) { onExchange = { _, _ -> } },
            Failure("읽을 수 없는 토큰 응답", "unknown", remains = true) { onExchange = { it, _ -> it.reply(200, "canary") } },
            Failure("업로드만 허락함", "scope", remains = true) { scope = UPLOAD },
            Failure("채널 읽기만 허락함", "scope", remains = true) { scope = READ },
            Failure("허락한 scope 를 모름", "scope", remains = true) { scope = null },
            Failure("refresh token 없음", "no_refresh_token", remains = true) { refreshToken = false },
            Failure("채널 없음", "no_channel", remains = true) { channels = channelList() },
            Failure("items 가 없음", "no_channel", remains = true) { channels = """{"kind":"youtube#channelListResponse"}""" },
            Failure("채널이 둘", "many_channels", remains = true) { channels = channelList(youtubeId() to "하나", youtubeId() to "둘") },
            Failure("모르는 채널 ID", "failed", remains = true) { channels = channelList("canary" to "이름") },
            Failure("이름이 비어 있음", "failed", remains = true) { channels = channelList(youtubeId() to " \n") },
            Failure("채널을 읽지 못함", "failed", remains = true) { onChannels = { it, _ -> it.reply(403, """{"error":{"code":403}}""") } },
            Failure("채널 응답을 잃음", "failed", remains = true) { onChannels = { _, _ -> } },
        )
    }
}
