package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthSignIn
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.global.audit.AuditStore
import foundry.support.Contracts
import foundry.support.FakeAuthServer
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.reply
import foundry.support.request
import foundry.support.store
import foundry.support.whileFailing
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionOperations
import tools.jackson.databind.JsonNode
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 실제 PostgreSQL 에서 연결 상태의 조건부 갱신, 감사와의 원자성, API 흐름을 본다. 행과 토큰 파일이 하나뿐이라 테스트마다 지운다. */
@PostgresApiTest
class ProviderConnectionPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val store: ConnectionStore,
    private val access: ChatGptAccess,
    private val file: CredentialFile,
    private val server: FakeAuthServer,
    private val client: OAuthClient,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
) {
    private val admin: TestUser = jdbc.addUser(passwords, admin = true)
    private val session = admin.openSession(port).also { verifyMfa() }

    @BeforeEach
    fun clear() {
        jdbc.sql("DELETE FROM provider_connections").update()
        file.locked(Duration.ofSeconds(5)) { file.clearTokens() }
        server.onRefresh = { with(server) { it.replyTokens() } }
    }

    @AfterEach
    fun `database holds no secret`() {
        listOf("provider_connections", "audit_log").forEach { table ->
            val rows = jdbc.sql("SELECT t::text FROM $table t").query(String::class.java).list()
            assertTrue(rows.none { "canary" in it.orEmpty() || "urn:uuid:" in it.orEmpty() }, table)
        }
    }

    @Test
    fun `changes apply only to the same connection in the right state`() {
        assertNull(store.find())
        val id = UUID.randomUUID()
        store.connect(id, admin.id)
        val stale = UUID.randomUUID()
        store.markRefreshed(stale)
        store.requireRelogin(stale)
        assertFalse(store.disconnect(stale, RemoteRevocation.CONFIRMED))
        assertFalse(store.consentToScheduledUse(stale))
        store.find()!!.let {
            assertEquals(listOf(id, ConnectionStatus.CONNECTED, admin.id, true), listOf(it.connectionId, it.status, it.connectedBy, it.ownerActive))
            assertEquals(listOf(null, null, null), listOf(it.lastRefreshedAt, it.scheduledUseConsentedAt, it.remoteRevocation))
        }

        store.markRefreshed(id)
        assertNotNull(store.find()!!.lastRefreshedAt)
        assertTrue(store.consentToScheduledUse(id))
        val consentedAt = store.find()!!.scheduledUseConsentedAt
        assertNotNull(consentedAt)
        assertFalse(store.consentToScheduledUse(id))
        assertEquals(consentedAt, store.find()!!.scheduledUseConsentedAt)
        assertFalse(store.withdrawScheduledUse(stale))

        // 동의가 켜진 채로 재로그인 상태가 되면 제약에 걸리지 않고 함께 꺼진다
        store.requireRelogin(id)
        store.find()!!.let { assertEquals(listOf(ConnectionStatus.RELOGIN_REQUIRED, null), listOf(it.status, it.scheduledUseConsentedAt)) }
        assertFalse(store.consentToScheduledUse(id))
        val refreshedAt = store.find()!!.lastRefreshedAt
        store.markRefreshed(id)
        assertEquals(refreshedAt, store.find()!!.lastRefreshedAt)

        assertTrue(store.disconnect(id, RemoteRevocation.UNCONFIRMED))
        assertFalse(store.disconnect(id, RemoteRevocation.UNCONFIRMED))
        store.requireRelogin(id)
        store.find()!!.let { assertEquals(listOf(ConnectionStatus.DISCONNECTED, RemoteRevocation.UNCONFIRMED), listOf(it.status, it.remoteRevocation)) }
        // 나중에 확인한 해지는 적고, 확인한 해지는 되돌리지 않는다
        assertTrue(store.disconnect(id, RemoteRevocation.CONFIRMED))
        assertFalse(store.disconnect(id, RemoteRevocation.UNCONFIRMED))
        assertEquals(RemoteRevocation.CONFIRMED, store.find()!!.remoteRevocation)
    }

    @Test
    fun `new connection starts clean`() {
        val first = UUID.randomUUID()
        store.connect(first, admin.id)
        store.markRefreshed(first)
        store.consentToScheduledUse(first)
        val next = jdbc.addUser(passwords, admin = true)
        val connectedAt = store.find()!!.connectedAt
        listOf(true, false).forEach { disconnected ->
            if (disconnected) store.disconnect(store.find()!!.connectionId, RemoteRevocation.CONFIRMED)
            val id = UUID.randomUUID()
            store.connect(id, next.id)
            val connection = store.find()!!
            assertEquals(listOf(id, ConnectionStatus.CONNECTED, next.id), listOf(connection.connectionId, connection.status, connection.connectedBy))
            assertEquals(listOf(null, null, null), listOf(connection.lastRefreshedAt, connection.scheduledUseConsentedAt, connection.remoteRevocation))
            assertTrue(connection.connectedAt > connectedAt)
            store.consentToScheduledUse(id)
            store.markRefreshed(id)
        }
        assertEquals(1, jdbc.count("provider_connections"))
    }

    @Test
    fun `owner who lost the role gets no token`() {
        connect(expiresAt = Instant.now())
        val requests = server.requests.get()
        listOf("enabled = FALSE", "is_admin = FALSE").forEach { change ->
            jdbc.sql("UPDATE users SET enabled = TRUE, is_admin = TRUE WHERE id = ?").param(admin.id).update()
            assertTrue(store.find()!!.ownerActive)
            jdbc.sql("UPDATE users SET $change WHERE id = ?").param(admin.id).update()
            assertRefused(AccessRefusal.OWNER_INACTIVE)
        }
        assertEquals(requests, server.requests.get())
    }

    @Test
    fun `connection lives from login to disconnect`() {
        login()
        assertEquals("CONNECTED", state("GET", "")["status"].asString())
        val id = store.find()!!.connectionId
        assertRefused(AccessRefusal.CONSENT_REQUIRED, UsePurpose.SCHEDULED_JOB)

        // 만료된 토큰을 갱신하면 조회에 시각이 나온다
        file.store(id, server, Instant.now())
        assertTrue(access.accessToken(admin.id, UsePurpose.USER_REQUEST).startsWith("access-canary-"))
        assertFalse(state("GET", "")["lastRefreshedAt"].isNull)

        val consentedAt = state("PUT", CONSENT)["scheduledUseConsentedAt"].asString()
        assertEquals(consentedAt, state("PUT", CONSENT)["scheduledUseConsentedAt"].asString())
        access.accessToken(admin.id, UsePurpose.SCHEDULED_JOB)

        // 동의가 켜진 채로 거절된다
        file.store(id, server, Instant.now())
        server.onRefresh = { it.reply(400, """{"error":"invalid_grant"}""") }
        assertRefused(AccessRefusal.RELOGIN_REQUIRED, UsePurpose.SCHEDULED_JOB)
        state("GET", "").let {
            assertEquals("RELOGIN_REQUIRED", it["status"].asString())
            assertTrue(it["scheduledUseConsentedAt"].isNull)
        }
        assertError(422, "UNPROCESSABLE_REQUEST", request(port, "PUT", PATH + CONSENT, *session.headers), "/connection")

        login()
        assertEquals("CONNECTED", state("GET", "")["status"].asString())
        state("PUT", CONSENT)
        repeat(2) { state("DELETE", CONSENT) }
        repeat(2) {
            val gone = state("DELETE", "")
            assertEquals(listOf("DISCONNECTED", "CONFIRMED"), listOf("status", "remoteRevocation").map { gone[it].asString() })
        }
        assertNull(file.read()!!.tokens)
        val actions = jdbc.sql("SELECT action FROM audit_log WHERE actor_id = ? AND entity_type = 'PROVIDER_CONNECTION' AND channel_id IS NULL ORDER BY created_at")
            .param(admin.id).query(String::class.java).list()
        assertEquals(
            listOf(
                "PROVIDER_CONNECTED", "SCHEDULED_USE_CONSENTED", "PROVIDER_CONNECTED",
                "SCHEDULED_USE_CONSENTED", "SCHEDULED_USE_CONSENT_WITHDRAWN", "PROVIDER_DISCONNECTED",
            ),
            actions,
        )
        val details = jdbc.sql("SELECT safe_details::text FROM audit_log WHERE actor_id = ? AND action = 'PROVIDER_DISCONNECTED'")
            .param(admin.id).query(String::class.java).list()
        assertEquals(listOf("""{"remoteRevocation": "CONFIRMED"}"""), details)
    }

    /** 앱의 로그인은 2단계 인증을 확인하지 않은 세션으로도 된다. 저장하지 못하면 토큰을 해지한다. */
    @Test
    fun `app sign-in is stored with its audit record or not at all`() {
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() - INTERVAL '1 day' WHERE user_id = ?").param(admin.id).update()
        val revoked = server.revokeRequests.size
        val failed = browse()
        jdbc.whileFailing("INSERT", "audit_log", "NEW.actor_id = '${admin.id}'") {
            assertError(422, "UNPROCESSABLE_REQUEST", complete(failed), "/signIn")
        }
        assertNull(store.find())
        assertNull(file.read()!!.tokens)
        assertEquals(revoked + 1, server.revokeRequests.size)

        val response = complete(browse())
        assertEquals(200, response.statusCode(), response.body())
        assertEquals("CONNECTED", Contracts.json.readTree(response.body())["status"].asString())
        val connection = store.find()!!
        assertEquals(listOf(file.read()!!.tokens!!.connectionId, admin.id), listOf(connection.connectionId, connection.connectedBy))
        val recorded = jdbc.sql("SELECT entity_id || ' ' || safe_details::text FROM audit_log WHERE actor_id = ? AND action = 'PROVIDER_CONNECTED'")
            .param(admin.id).query(String::class.java).list()
        assertEquals(listOf("${connection.connectionId} {}"), recorded)
        assertTrue(access.accessToken(admin.id, UsePurpose.USER_REQUEST).startsWith("access-canary-"))
    }

    @Test
    fun `login is stored with its audit record or not at all`() {
        val revoked = server.revokeRequests.size
        jdbc.whileFailing("INSERT", "audit_log", "NEW.actor_id = '${admin.id}'") {
            assertThrows(ConnectionException::class.java) { login() }
        }
        assertNull(store.find())
        assertNull(file.read()!!.tokens)
        assertEquals(revoked + 1, server.revokeRequests.size)
    }

    @Test
    fun `disconnect without its audit record is not recorded but the tokens are gone`() {
        connect(expiresAt = Instant.now().plusSeconds(3600))
        jdbc.whileFailing("INSERT", "audit_log", "NEW.actor_id = '${admin.id}'") {
            assertError(500, "INTERNAL_ERROR", request(port, "DELETE", PATH, *session.headers))
        }
        assertEquals(ConnectionStatus.CONNECTED, store.find()!!.status)
        assertEquals("RELOGIN_REQUIRED", state("GET", "")["status"].asString())
        // 앞의 해지 결과를 저장하지 못했으므로 확인하지 못한 것으로 남긴다
        assertEquals("UNCONFIRMED", state("DELETE", "")["remoteRevocation"].asString())
    }

    @Test
    fun `one consent and withdrawal are recorded for an unenrolled owner and scheduled access stops`() {
        jdbc.sql("DELETE FROM user_mfa WHERE user_id = ?").param(admin.id).update()
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = NULL WHERE user_id = ?").param(admin.id).update()
        connect(expiresAt = Instant.now().plusSeconds(3600))
        val before = server.requests.get()

        jdbc.whileFailing("INSERT", "audit_log", "NEW.actor_id = '${admin.id}'") {
            assertError(500, "INTERNAL_ERROR", request(port, "PUT", PATH + CONSENT, *session.headers))
        }
        assertNull(store.find()!!.scheduledUseConsentedAt)
        assertRefused(AccessRefusal.CONSENT_REQUIRED, UsePurpose.SCHEDULED_JOB)

        val consenting = state("PUT", CONSENT)["scheduledUseConsentedAt"]
        assertFalse(consenting.isNull)
        assertEquals(consenting, state("PUT", CONSENT)["scheduledUseConsentedAt"])
        access.accessToken(admin.id, UsePurpose.SCHEDULED_JOB)
        repeat(2) { assertTrue(state("DELETE", CONSENT)["scheduledUseConsentedAt"].isNull) }
        assertRefused(AccessRefusal.CONSENT_REQUIRED, UsePurpose.SCHEDULED_JOB)
        assertEquals(before, server.requests.get())

        val actions = jdbc.sql("SELECT action FROM audit_log WHERE actor_id = ? AND entity_type = 'PROVIDER_CONNECTION' ORDER BY created_at")
            .param(admin.id).query(String::class.java).list()
        assertEquals(listOf("SCHEDULED_USE_CONSENTED", "SCHEDULED_USE_CONSENT_WITHDRAWN"), actions)
    }

    @Test
    fun `consent sees TOTP enrollment committed while it was waiting to authorize`() {
        jdbc.sql("DELETE FROM user_mfa WHERE user_id = ?").param(admin.id).update()
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() - INTERVAL '10 minutes' WHERE user_id = ?").param(admin.id).update()
        connect(expiresAt = Instant.now().plusSeconds(3600))
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.prepareStatement("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE").use {
                it.setObject(1, admin.id)
                it.execute()
            }
            val response = CompletableFuture.supplyAsync { request(port, "PUT", PATH + CONSENT, *session.headers) }
            await().atMost(Duration.ofSeconds(9)).until { holder.blocksAnother() }
            holder.prepareStatement(ENROLL_TOTP).use {
                it.setObject(1, admin.id)
                it.setBytes(2, ByteArray(48))
                it.executeUpdate()
            }
            holder.commit()
            assertError(403, "RECENT_MFA_REQUIRED", response.get(10, TimeUnit.SECONDS))
        }
        assertNull(store.find()!!.scheduledUseConsentedAt)
        assertEquals(0, jdbc.count("audit_log WHERE actor_id = ? AND action = 'SCHEDULED_USE_CONSENTED'", admin.id))
    }

    @Test
    fun `second factor older than ten minutes changes nothing`() {
        connect(expiresAt = Instant.now().plusSeconds(3600))
        val revoked = server.revokeRequests.size
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() - INTERVAL '10 minutes' WHERE user_id = ?").param(admin.id).update()
        listOf("DELETE" to PATH, "PUT" to PATH + CONSENT).forEach { (method, path) ->
            assertError(403, "RECENT_MFA_REQUIRED", request(port, method, path, *session.headers))
        }
        assertEquals(revoked, server.revokeRequests.size)
        assertNotNull(file.read()!!.tokens)
        store.find()!!.let { assertEquals(listOf(ConnectionStatus.CONNECTED, null), listOf(it.status, it.scheduledUseConsentedAt)) }
        state("DELETE", CONSENT)
    }

    /** 이 사용자의 TOTP 를 켜고 세션을 방금 확인한 것으로 만든다. 등록과 확인은 `MfaPostgresTest` 가 본다. */
    private fun verifyMfa() {
        jdbc.sql(ENROLL_TOTP)
            .params(admin.id, ByteArray(48)).update()
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() WHERE user_id = ?").param(admin.id).update()
    }

    private fun connect(expiresAt: Instant) {
        val id = UUID.randomUUID()
        file.store(id, server, expiresAt)
        store.connect(id, admin.id)
    }

    /** 명령의 로그인은 cli 역할에만 있으므로 같은 빈으로 만들어 쓴다. */
    private fun login() = ChatGptLogin(store, file, client, OAuthSignIn(server.endpoints, client), audit, transactions)
        .login(Actor(admin.id, admin.loginId, admin = true), port = null, "trace", FakeAuthServer::signIn)

    /** 앱에서 시작해 로그인하고, 브라우저 주소창에 남는 주소를 돌려준다. */
    private fun browse(): String {
        val response = request(port, "POST", "$PATH/sign-in", *session.headers)
        assertEquals(200, response.statusCode(), response.body())
        return FakeAuthServer.redirect(URI(Contracts.json.readTree(response.body())["signInUrl"].asString())).toString()
    }

    private fun complete(callbackUrl: String) = request(
        port, "POST", "$PATH/sign-in/complete", *session.headers,
        body = Contracts.json.writeValueAsString(mapOf("callbackUrl" to callbackUrl)),
    )

    private fun state(method: String, suffix: String): JsonNode {
        val response = request(port, method, PATH + suffix, *session.headers)
        assertEquals(200, response.statusCode(), response.body())
        assertFalse("canary" in response.body())
        return Contracts.json.readTree(response.body())
    }

    private fun assertRefused(expected: AccessRefusal, purpose: UsePurpose = UsePurpose.USER_REQUEST) {
        val failure = assertThrows(AccessRefusedException::class.java) { access.accessToken(admin.id, purpose) }
        assertEquals(expected, failure.refusal)
    }

    private companion object {
        const val PATH = "/api/v1/provider-connections/chatgpt"
        const val CONSENT = "/scheduled-use-consent"
        const val ENROLL_TOTP =
            "INSERT INTO user_mfa (user_id, key_id, secret_ciphertext, enabled_at) VALUES (?, '0123456789abcdef', ?, now())"
    }
}
