package foundry

import foundry.adapter.chatgpt.OAuthClient
import foundry.application.ActionNotAllowedException
import foundry.application.UnprocessableRequestException
import foundry.application.auth.Actor
import foundry.application.connection.AuthServer
import foundry.application.connection.ChatGptConnections
import foundry.application.connection.ConnectionException
import foundry.application.connection.ConnectionState
import foundry.application.connection.ConnectionStatus.CONNECTED
import foundry.application.connection.ConnectionStatus.DISCONNECTED
import foundry.application.connection.ConnectionStatus.RELOGIN_REQUIRED
import foundry.application.connection.RemoteRevocation.CONFIRMED
import foundry.application.connection.RemoteRevocation.UNCONFIRMED
import foundry.application.connection.TokenFile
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
        val state = connections.disconnect(otherAdmin, "trace")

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

        assertState(DISCONNECTED, CONFIRMED, connections.disconnect(owner, "trace"))
        assertEquals(1, server.revokeRequests.size)
        assertEquals(1, audit.events.size)
    }

    @Test
    fun `failed revocation still deletes the tokens`() {
        connect()
        server.revokeStatus = 500
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnect(owner, "trace"))
        assertNull(tokens)

        connect()
        // 응답하지 않는 서버를 오래 기다리지 않는다
        val silent = OAuthClient(server.endpoints, clock, revokeTimeout = Duration.ZERO)
        assertState(DISCONNECTED, UNCONFIRMED, connections(auth = silent).disconnect(owner, "trace"))
        assertNull(tokens)
    }

    @Test
    fun `connection without a token cannot confirm the revocation`() {
        val connectionId = connect()
        file.locked(Duration.ofSeconds(5)) { file.clearTokens() }
        store.requireRelogin(connectionId)
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnect(owner, "trace"))
        assertEquals(0, server.requests.get())
        assertEquals(listOf("PROVIDER_DISCONNECTED"), audit.actions)
    }

    @Test
    fun `token of a login that never finished is revoked too`() {
        // 행이 없다
        file.store(UUID.randomUUID(), server, clock.now)
        assertState(DISCONNECTED, null, connections.disconnect(owner, "trace"))
        assertNull(tokens)
        server.revokeStatus = 500
        file.store(UUID.randomUUID(), server, clock.now)
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnect(owner, "trace"))
        assertEquals(emptyList<String>(), audit.actions)

        // 다른 연결의 행이 있다. 남은 토큰을 해지해도 그 연결의 해지를 확인한 것은 아니다
        store.connect(UUID.randomUUID(), owner.userId)
        server.revokeStatus = 200
        file.store(UUID.randomUUID(), server, clock.now)
        assertState(DISCONNECTED, UNCONFIRMED, connections.disconnect(owner, "trace"))
        assertNull(tokens)
        assertEquals(3, server.revokeRequests.size)
    }

    @Test
    fun `tokens that cannot be deleted leave the connection as it is`() {
        connect()
        val stuck = object : TokenFile by file {
            override fun clearTokens() = throw ConnectionException("지울 수 없습니다")
        }
        val failure = assertThrows(ConnectionException::class.java) { connections(file = stuck).disconnect(owner, "trace") }
        assertNoSecret(failure)
        assertEquals(CONNECTED, store.find()!!.status)
        assertEquals(emptyList<String>(), audit.actions)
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
        assertThrows(ConnectionException::class.java) { connections(file = busy).disconnect(owner, "trace") }
        assertEquals(CONNECTED, status())
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `consent is given once by the owner`() {
        assertNotConnected { connections.consentToScheduledUse(owner, "trace") }
        connect()
        assertThrows(ActionNotAllowedException::class.java) { connections.consentToScheduledUse(otherAdmin, "trace") }
        assertNull(connections.status(owner).scheduledUseConsentedAt)

        val first = connections.consentToScheduledUse(owner, "trace").scheduledUseConsentedAt
        assertNotNull(first)
        assertEquals(first, connections.consentToScheduledUse(owner, "trace").scheduledUseConsentedAt)
        assertEquals(listOf("SCHEDULED_USE_CONSENTED"), audit.actions)

        repeat(2) { assertNull(connections.withdrawScheduledUse(otherAdmin, "trace").scheduledUseConsentedAt) }
        assertEquals(listOf("SCHEDULED_USE_CONSENTED", "SCHEDULED_USE_CONSENT_WITHDRAWN"), audit.actions)
    }

    @Test
    fun `consent needs usable tokens`() {
        connect(refreshStartedAt = clock.now.minusSeconds(61))
        assertNotConnected { connections.consentToScheduledUse(owner, "trace") }
        assertNull(store.find()!!.scheduledUseConsentedAt)
        assertEquals(DISCONNECTED, connections.disconnect(owner, "trace").status)
        assertNotConnected { connections.consentToScheduledUse(owner, "trace") }
        assertEquals(DISCONNECTED, connections.withdrawScheduledUse(owner, "trace").status)
    }

    @Test
    fun `only an admin may look or change`() {
        connect()
        listOf<(Actor) -> Any>(
            { connections.status(it) },
            { connections.disconnect(it, "trace") },
            { connections.consentToScheduledUse(it, "trace") },
            { connections.withdrawScheduledUse(it, "trace") },
        ).forEach { call -> assertThrows(ActionNotAllowedException::class.java) { call(member) } }
        assertEquals(0, server.requests.get())
        assertEquals(CONNECTED, status())
    }

    @Test
    fun `disconnect inside a transaction is a bug`() {
        connect()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        try {
            assertThrows(IllegalStateException::class.java) { connections.disconnect(owner, "trace") }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }
        assertEquals(0, server.requests.get())
    }

    private fun connections(
        file: TokenFile = this.file,
        auth: AuthServer = OAuthClient(server.endpoints, clock),
    ) = ChatGptConnections(store, file, auth, FakeAuthStore(), audit, TransactionOperations.withoutTransaction(), clock)

    private fun status() = connections.status(owner).status

    private fun assertState(status: Any, revocation: Any?, state: ConnectionState) =
        assertEquals(listOf(status, revocation), listOf(state.status, state.remoteRevocation))

    private fun assertNotConnected(call: () -> Any) {
        val failure = assertThrows(UnprocessableRequestException::class.java) { call() }
        assertEquals(setOf("connection"), failure.reasons.keys)
        assertTrue(audit.actions.none { it == "SCHEDULED_USE_CONSENTED" })
    }
}
