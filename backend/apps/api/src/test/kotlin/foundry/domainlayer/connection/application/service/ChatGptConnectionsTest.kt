package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.application.port.out.ActiveSession
import foundry.domainlayer.auth.application.port.out.SessionStore
import foundry.domainlayer.auth.application.service.LockedSessions
import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.application.service.RecentMfaRequiredException
import foundry.domainlayer.auth.application.service.SessionEndedException
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.MfaStatus
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.application.port.out.AuthServer
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus.CONNECTED
import foundry.domainlayer.connection.domain.model.ConnectionStatus.DISCONNECTED
import foundry.domainlayer.connection.domain.model.ConnectionStatus.RELOGIN_REQUIRED
import foundry.domainlayer.connection.domain.model.RemoteRevocation.CONFIRMED
import foundry.domainlayer.connection.domain.model.RemoteRevocation.UNCONFIRMED
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.UnprocessableRequestException
import foundry.support.ChatGptFixture
import foundry.support.FakeAuthServer
import foundry.support.FakeAuthStore
import foundry.support.store
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.nio.file.Files
import java.time.Duration
import java.util.UUID

/** 상태 판정, 해제, 예약 작업 동의. */
class ChatGptConnectionsTest : ChatGptFixture() {
    /** 확인한 세션의 ID. */
    private val verified = mutableSetOf<UUID>()
    private val authStore = FakeAuthStore()
    private val active = mutableMapOf<String, ActiveSession>()
    private val sessions = object : SessionStore by authStore {
        override fun findActive(tokenHash: String): ActiveSession? = active[tokenHash]
        override fun verifiedWithin(sessionId: UUID, window: Duration) = sessionId in verified
    }
    private val connections = connections()
    private val otherAdmin = Actor(UUID.randomUUID(), "other", admin = true)
    private val member = Actor(UUID.randomUUID(), "member", admin = false)

    @Test
    fun `status compares the row with the token file`() {
        assertEquals(DISCONNECTED, status())
        val connectionId = connect()
        store.consentToScheduledUse(connectionId)
        assertEquals(CONNECTED, status())

        val path = dir.resolve("credentials.json")
        val good = Files.readString(path)
        Files.writeString(path, good.replace(connectionId.toString(), UUID.randomUUID().toString()))
        assertEquals(RELOGIN_REQUIRED, status())
        assertNull(connections.status(owner).scheduledUseConsentedAt)
        Files.writeString(path, good.dropLast(5))
        assertEquals(RELOGIN_REQUIRED, status())
        Files.delete(path)
        assertEquals(RELOGIN_REQUIRED, status())
        assertEquals(CONNECTED, store.find()!!.status, "조회는 고치지 않는다")

        Files.createDirectory(path)
        assertThrows(ConnectionException::class.java) { status() }
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `refresh in progress looks connected for a minute`() {
        connect(refreshStartedAt = clock.now)
        clock.advance(Duration.ofSeconds(60))
        assertEquals(CONNECTED, status())
        clock.advance(Duration.ofSeconds(1))
        assertEquals(RELOGIN_REQUIRED, status())
    }

    @Test
    fun `status neither waits for nor opens the lock`() {
        connect()
        file.locked(Duration.ofSeconds(5)) { assertEquals(CONNECTED, status()) }
        Files.delete(dir.resolve("credentials.lock"))
        assertEquals(CONNECTED, status())
        assertFalse(Files.exists(dir.resolve("credentials.lock")))
    }

    @Test
    fun `disconnect revokes, deletes and records once`() {
        val connectionId = connect()
        store.consentToScheduledUse(connectionId)
        val state = connections.disconnectByCommand(otherAdmin, "trace")

        assertState(DISCONNECTED, CONFIRMED, state)
        assertNull(state.scheduledUseConsentedAt)
        assertEquals(
            mapOf("token" to "refresh-canary-1", "token_type_hint" to "refresh_token", "client_id" to FakeAuthServer.CLIENT_ID),
            server.revokeRequests.single(),
        )
        assertNull(tokens)
        val event = audit.events.single()
        assertEquals(
            listOf(otherAdmin.userId, null, "PROVIDER_DISCONNECTED", "PROVIDER_CONNECTION", connectionId, "trace"),
            listOf(event.actorId, event.channelId, event.action, event.entityType, event.entityId, event.traceId),
        )
        assertEquals(mapOf("remoteRevocation" to "CONFIRMED"), event.details)

        assertState(DISCONNECTED, CONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertEquals(1, server.revokeRequests.size)
        assertEquals(1, audit.events.size)
    }

    @Test
    fun `failed revocation still deletes the tokens`() {
        connect()
        server.revokeStatus = 500
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertNull(tokens)

        connect()
        // 응답하지 않는 서버를 오래 기다리지 않는다
        val silent = OAuthClient(server.endpoints, clock, revokeTimeout = Duration.ZERO)
        assertState(DISCONNECTED, UNCONFIRMED, connections(auth = silent).disconnectByCommand(owner, "trace"))
        assertNull(tokens)
    }

    @Test
    fun `connection without a token cannot confirm the revocation`() {
        val connectionId = connect()
        file.locked(Duration.ofSeconds(5)) { file.clearTokens() }
        store.requireRelogin(connectionId)
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertEquals(0, server.requests.get())
        assertEquals(listOf(connectionId to "UNCONFIRMED"), disconnected())
    }

    @Test
    fun `interrupted refresh cannot confirm the revocation`() {
        // 해지한 것은 옛 토큰이고, 서버가 새로 발급했을 토큰은 모른다
        val connectionId = connect(refreshStartedAt = clock.now)
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertEquals(1, server.revokeRequests.size)
        assertEquals(listOf(connectionId to "UNCONFIRMED"), disconnected())
    }

    @Test
    fun `token of a login that never finished is revoked and recorded`() {
        val first = UUID.randomUUID()
        file.store(first, server, clock.now)
        assertState(DISCONNECTED, null, connections.disconnectByCommand(owner, "trace"))
        assertNull(tokens)
        server.revokeStatus = 500
        val second = UUID.randomUUID()
        file.store(second, server, clock.now)
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertNull(tokens)
        assertEquals(listOf(first to "CONFIRMED", second to "UNCONFIRMED"), disconnected())

        // 남은 토큰이 없으면 아무것도 남기지 않는다
        assertState(DISCONNECTED, null, connections.disconnectByCommand(owner, "trace"))
        assertEquals(2, audit.events.size)
    }

    @Test
    fun `token of another connection does not decide the revocation of this one`() {
        val current = UUID.randomUUID()
        store.connect(current, owner.userId)
        val other = UUID.randomUUID()
        file.store(other, server, clock.now)
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertNull(tokens)
        assertEquals(setOf(other to "CONFIRMED", current to "UNCONFIRMED"), disconnected().toSet())
        assertEquals(2, audit.events.size)
    }

    @Test
    fun `finished disconnect keeps its result`() {
        val done = connect()
        connections.disconnectByCommand(owner, "trace")
        audit.events.clear()

        server.revokeStatus = 500
        val other = UUID.randomUUID()
        file.store(other, server, clock.now)
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertNull(tokens)
        assertEquals(listOf(other to "UNCONFIRMED"), disconnected())
        store.find()!!.let { assertEquals(listOf(done, CONFIRMED), listOf(it.connectionId, it.remoteRevocation)) }
    }

    @Test
    fun `tokens that cannot be deleted still end the connection`() {
        val connectionId = connect()
        val failure = assertThrows(ConnectionException::class.java) { connections(file = undeletable()).disconnectByCommand(owner, "trace") }
        assertEquals("지울 수 없습니다", failure.message)
        // 원격에서 해지된 토큰을 내주지 않는다
        store.find()!!.let { assertEquals(listOf(DISCONNECTED, CONFIRMED), listOf(it.status, it.remoteRevocation)) }
        val access = ChatGptAccess(store, file, OAuthClient(server.endpoints, clock), clock)
        val refused = assertThrows(AccessRefusedException::class.java) { access.accessToken(owner.userId, UsePurpose.USER_REQUEST) }
        assertEquals(AccessRefusal.NOT_CONNECTED, refused.refusal)

        // 다음 해제가 남은 토큰을 지운다. 이미 확인한 해지는 다시 실패해도 그대로다
        assertNotNull(tokens)
        server.revokeStatus = 500
        assertState(DISCONNECTED, CONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertNull(tokens)
        assertEquals(listOf(connectionId to "CONFIRMED", connectionId to "UNCONFIRMED"), disconnected())
    }

    @Test
    fun `later disconnect can confirm the revocation`() {
        val connectionId = connect()
        server.revokeStatus = 500
        assertThrows(ConnectionException::class.java) { connections(file = undeletable()).disconnectByCommand(owner, "trace") }
        server.revokeStatus = 200
        assertState(DISCONNECTED, CONFIRMED, connections.disconnectByCommand(owner, "trace"))
        assertEquals(listOf(connectionId to "UNCONFIRMED", connectionId to "CONFIRMED"), disconnected())
    }

    @Test
    fun `busy token file changes nothing`() {
        connect()
        val busy = object : TokenFile by file {
            override fun <T> locked(wait: Duration, action: () -> T): T {
                assertEquals(Duration.ofSeconds(10), wait)
                throw ConnectionException("다른 작업이 쓰고 있습니다")
            }
        }
        assertThrows(ConnectionException::class.java) { connections(file = busy).disconnectByCommand(owner, "trace") }
        assertEquals(CONNECTED, status())
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `consent is given once by the owner`() {
        assertNotConnected { connections.consentToScheduledUse(session(owner), "trace") }
        connect()
        assertThrows(ActionNotAllowedException::class.java) { connections.consentToScheduledUse(session(otherAdmin), "trace") }
        assertNull(connections.status(owner).scheduledUseConsentedAt)

        val unenrolled = session(owner, recent = false, enrolled = false)
        val first = connections.consentToScheduledUse(unenrolled, "trace").scheduledUseConsentedAt
        assertNotNull(first)
        assertEquals(first, connections.consentToScheduledUse(unenrolled, "trace").scheduledUseConsentedAt)
        assertEquals(listOf("SCHEDULED_USE_CONSENTED"), audit.actions)

        repeat(2) { assertNull(connections.withdrawScheduledUse(otherAdmin, "trace").scheduledUseConsentedAt) }
        assertEquals(listOf("SCHEDULED_USE_CONSENTED", "SCHEDULED_USE_CONSENT_WITHDRAWN"), audit.actions)
    }

    @Test
    fun `consent needs usable tokens`() {
        connect(refreshStartedAt = clock.now.minusSeconds(61))
        assertNotConnected { connections.consentToScheduledUse(session(owner), "trace") }
        assertNull(store.find()!!.scheduledUseConsentedAt)
        assertEquals(DISCONNECTED, connections.disconnectByCommand(owner, "trace").status)
        assertNotConnected { connections.consentToScheduledUse(session(owner), "trace") }
        assertEquals(DISCONNECTED, connections.withdrawScheduledUse(owner, "trace").status)
    }

    @Test
    fun `only an admin may look or change`() {
        connect()
        listOf<(Actor) -> Any>(
            { connections.status(it) },
            { connections.disconnect(session(it), "trace") },
            { connections.disconnectByCommand(it, "trace") },
            { connections.consentToScheduledUse(session(it), "trace") },
            { connections.withdrawScheduledUse(it, "trace") },
        ).forEach { call -> assertThrows(ActionNotAllowedException::class.java) { call(member) } }
        assertEquals(0, server.requests.get())
        assertEquals(CONNECTED, status())
    }

    @Test
    fun `an enrolled admin needs a recent second factor for consent or disconnect but not for withdrawal`() {
        val connectionId = connect()
        val stale = session(owner, recent = false)
        assertThrows(RecentMfaRequiredException::class.java) { connections.disconnect(stale, "trace") }
        assertThrows(RecentMfaRequiredException::class.java) { connections.consentToScheduledUse(stale, "trace") }
        assertEquals(0, server.requests.get())
        assertNotNull(tokens)
        assertNull(store.find()!!.scheduledUseConsentedAt)
        assertEquals(0, audit.events.size)

        store.consentToScheduledUse(connectionId)
        assertNull(connections.withdrawScheduledUse(owner, "trace").scheduledUseConsentedAt)
        assertState(DISCONNECTED, CONFIRMED, connections.disconnect(session(owner), "trace"))
    }

    @Test
    fun `consent checks current enrollment role and session even when the request snapshot is valid`() {
        connect()
        val request = session(owner, recent = false, enrolled = false)
        val received = checkNotNull(active[request.tokenHash])
        active[request.tokenHash] = ActiveSession(received.sessionId, owner, received.expiresAt, true, null)
        assertThrows(RecentMfaRequiredException::class.java) { connections.consentToScheduledUse(request, "trace") }

        val demoted = Actor(owner.userId, owner.loginId, admin = false)
        active[request.tokenHash] = ActiveSession(received.sessionId, demoted, received.expiresAt, false, null)
        assertThrows(ActionNotAllowedException::class.java) { connections.consentToScheduledUse(request, "trace") }

        active.remove(request.tokenHash)
        assertThrows(SessionEndedException::class.java) { connections.consentToScheduledUse(request, "trace") }
        assertNull(connections.status(owner).scheduledUseConsentedAt)
        assertTrue(audit.events.isEmpty())
    }

    @Test
    fun `consent rejects a request admitted before MFA was disabled`() {
        connect()
        val admitted = session(owner)
        active[admitted.tokenHash] = ActiveSession(admitted.sessionId, owner, admitted.expiresAt, false, null)

        assertThrows(SessionEndedException::class.java) { connections.consentToScheduledUse(admitted, "trace") }
        assertNull(connections.status(owner).scheduledUseConsentedAt)
        assertTrue(audit.events.isEmpty())

        val fresh = Session(
            admitted.sessionId, owner, admitted.tokenHash, admitted.csrfToken, admitted.expiresAt,
            MfaStatus(enrolled = false, pending = false, verifiedAt = null),
        )
        assertNotNull(connections.consentToScheduledUse(fresh, "trace").scheduledUseConsentedAt)
    }

    @Test
    fun `disconnect inside a transaction is a bug`() {
        connect()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        try {
            assertThrows(IllegalStateException::class.java) { connections.disconnectByCommand(owner, "trace") }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }
        assertEquals(0, server.requests.get())
    }

    private fun connections(
        file: TokenFile = this.file,
        auth: AuthServer = OAuthClient(server.endpoints, clock),
    ) = ChatGptConnections(
        store, file, auth, RecentMfa(sessions), LockedSessions(sessions, authStore), audit,
        TransactionOperations.withoutTransaction(), clock,
    )

    private fun session(actor: Actor, recent: Boolean = true, enrolled: Boolean = true): Session {
        val id = UUID.randomUUID()
        val tokenHash = "hash-$id"
        val expiresAt = clock.now.plusSeconds(3600)
        val verifiedAt = clock.now.takeIf { recent }
        if (recent) verified += id
        active[tokenHash] = ActiveSession(id, actor, expiresAt, enrolled, verifiedAt)
        return Session(id, actor, tokenHash, "csrf", expiresAt, MfaStatus(enrolled, pending = false, verifiedAt))
    }

    private fun status() = connections.status(owner).status

    private fun undeletable() = object : TokenFile by file {
        override fun clearTokens() = throw ConnectionException("지울 수 없습니다")
    }

    /** 해제로 남긴 연결 ID 와 해지 결과. */
    private fun disconnected() = audit.events.map {
        assertEquals("PROVIDER_DISCONNECTED", it.action)
        it.entityId to it.details["remoteRevocation"]
    }

    private fun assertState(status: Any, revocation: Any?, state: ConnectionState) =
        assertEquals(listOf(status, revocation), listOf(state.status, state.remoteRevocation))

    private fun assertNotConnected(call: () -> Any) {
        val failure = assertThrows(UnprocessableRequestException::class.java) { call() }
        assertEquals(setOf("connection"), failure.reasons.keys)
        assertTrue(audit.actions.none { it == "SCHEDULED_USE_CONSENTED" })
    }
}
