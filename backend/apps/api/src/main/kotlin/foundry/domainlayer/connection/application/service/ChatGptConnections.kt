package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.application.service.LockedSessions
import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.connection.application.port.out.AuthServer
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.ProviderConnection
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.UnprocessableRequestException
import foundry.global.transaction.requireNoTransaction
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** 상태 조회, 해제, 예약 작업 동의. 모두 관리자만 쓰고, 해제할 때는 최근 2단계 인증을 요구하고, 동의할 때는 TOTP 를 켠 계정만 확인한다. */
@Service
class ChatGptConnections(
    private val connections: ConnectionStore,
    private val file: TokenFile,
    private val auth: AuthServer,
    private val recentMfa: RecentMfa,
    private val sessions: LockedSessions,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun status(actor: Actor): ConnectionState {
        requireAdmin(actor)
        return stateOf(connections.find())
    }

    fun disconnect(session: Session, traceId: String): ConnectionState {
        requireAdmin(session.actor)
        recentMfa.require(session.sessionId)
        return disconnectByCommand(session.actor, traceId)
    }

    /**
     * 인증 서버에 해지를 요청하고, 결과와 상관없이 토큰을 지운다. DB 의 연결과 다른 토큰도 지운다.
     * 토큰을 지우지 못해도 이미 해지했을 수 있으므로 해제한 상태로 저장한 뒤 실패한다. 다시 해제하면 남은 토큰을 지운다.
     *
     * 명령에는 세션이 없어 2단계 인증을 확인하지 않는다. API 는 [disconnect] 를 부른다.
     */
    fun disconnectByCommand(actor: Actor, traceId: String): ConnectionState {
        requireNoTransaction()
        requireAdmin(actor)
        return file.locked(DISCONNECT_WAIT) {
            val saved = file.read()
            val tokens = saved?.tokens
            val revoked = tokens != null && auth.revoke(checkNotNull(saved.clientId), tokens.issued.refresh)
            // 갱신이 중간에 끝났으면 서버가 새로 발급한 토큰은 해지하지 못했을 수 있다
            val revocation =
                if (revoked && tokens?.refreshStartedAt == null) RemoteRevocation.CONFIRMED else RemoteRevocation.UNCONFIRMED
            val deletion = runCatching { file.clearTokens() }
            recordDisconnect(actor, tokens?.connectionId, revocation, traceId)
            deletion.getOrThrow()
            val connection = connections.find()
            val state = stateOf(connection)
            // 다른 연결의 토큰을 해지하지 못한 것은 DB 의 연결에 적을 수 없어 응답으로만 알린다
            val unrecorded = tokens != null && tokens.connectionId != connection?.connectionId &&
                revocation == RemoteRevocation.UNCONFIRMED
            if (unrecorded) state.copy(remoteRevocation = revocation) else state
        }
    }

    /** [revocation] 은 파일에 있던 [revokedId] 의 결과다. DB 의 연결이 아니면 그 연결의 해지는 확인하지 못한 것이다. */
    private fun recordDisconnect(actor: Actor, revokedId: UUID?, revocation: RemoteRevocation, traceId: String) {
        val currentId = connections.find()?.connectionId
        transactions.executeWithoutResult {
            val ended = mutableMapOf<UUID, RemoteRevocation>()
            if (revokedId != null) ended[revokedId] = revocation
            if (currentId != null) {
                val current = if (revokedId == currentId) revocation else RemoteRevocation.UNCONFIRMED
                if (connections.disconnect(currentId, current)) ended[currentId] = current
            }
            ended.forEach { (connectionId, result) ->
                val details = mapOf("remoteRevocation" to result.name)
                audit.record(connectionEvent(actor, "PROVIDER_DISCONNECTED", connectionId, traceId, details))
            }
        }
    }

    /** 연결한 본인만 켠다. 이미 켜져 있으면 처음 동의한 시각을 그대로 둔다. */
    fun consentToScheduledUse(session: Session, traceId: String): ConnectionState {
        requireNoTransaction()
        requireAdmin(session.actor)
        val connection = connections.find()
        requireOwner(session.actor, connection)
        requireConnected(connection)
        val connectionId = checkNotNull(connection).connectionId

        transactions.executeWithoutResult {
            val current = sessions.requireActive(session)
            val actor = current.actor
            requireAdmin(actor)
            val persisted = connections.find()?.takeIf {
                it.connectionId == connectionId && it.status == ConnectionStatus.CONNECTED
            } ?: throw notConnected()
            requireOwner(actor, persisted)
            if (current.mfaEnrolled) recentMfa.require(current.sessionId)
            if (connections.consentToScheduledUse(connectionId)) {
                audit.record(connectionEvent(actor, "SCHEDULED_USE_CONSENTED", connectionId, traceId))
            }
        }
        // 확인한 뒤 연결이 바뀌었으면 그 연결을 동의 결과로 돌려주지 않는다
        return requireConnected(connections.find()?.takeIf { it.connectionId == connectionId })
    }

    /** 멈추는 일은 늦어지지 않게 최근 2단계 인증을 요구하지 않는다. */
    fun withdrawScheduledUse(actor: Actor, traceId: String): ConnectionState {
        requireAdmin(actor)
        val connectionId = connections.find()?.connectionId ?: return stateOf(null)
        transactions.executeWithoutResult {
            if (connections.withdrawScheduledUse(connectionId)) {
                audit.record(connectionEvent(actor, "SCHEDULED_USE_CONSENT_WITHDRAWN", connectionId, traceId))
            }
        }
        return stateOf(connections.find())
    }

    private fun requireAdmin(actor: Actor) {
        if (!actor.admin) throw ActionNotAllowedException()
    }

    private fun requireOwner(actor: Actor, connection: ProviderConnection?) {
        if (connection != null && connection.connectedBy != actor.userId) throw ActionNotAllowedException()
    }

    private fun requireConnected(connection: ProviderConnection?): ConnectionState =
        stateOf(connection).takeIf { it.status == ConnectionStatus.CONNECTED } ?: throw notConnected()

    private fun notConnected() =
        UnprocessableRequestException(mapOf("connection" to "ChatGPT 에 연결된 상태가 아닙니다"))

    private fun stateOf(connection: ProviderConnection?) = connectionState(connection, file, clock.instant())

    private companion object {
        val DISCONNECT_WAIT: Duration = Duration.ofSeconds(10)
    }
}

/** 채널과 상관없는 기록이다. 토큰과 client_id 는 넣지 않는다. */
internal fun connectionEvent(
    actor: Actor, action: String, connectionId: UUID, traceId: String, details: Map<String, String> = emptyMap(),
) = AuditEvent(actor.userId, channelId = null, action, "PROVIDER_CONNECTION", connectionId, traceId, details)
